package codes.laurence.akashic.backend.kurrent

import codes.laurence.akashic.core.aggregate.CommandId
import codes.laurence.akashic.core.aggregate.CorrelationId
import codes.laurence.akashic.core.aggregate.EventReference
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.event.store.CommittedEvent
import codes.laurence.akashic.core.event.subscription.EventFilter
import codes.laurence.akashic.core.event.subscription.EventSubscription
import codes.laurence.akashic.core.event.subscription.EventSubscriptionStatus
import codes.laurence.akashic.core.event.subscription.SourceBatch
import codes.laurence.akashic.core.event.subscription.SubscriptionEvent
import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import codes.laurence.akashic.core.event.subscription.SubscriptionSourceLifecycle
import io.github.oshai.kotlinlogging.KotlinLogging
import io.kurrent.dbclient.Checkpointer
import io.kurrent.dbclient.KurrentDBClient
import io.kurrent.dbclient.Position
import io.kurrent.dbclient.ResolvedEvent
import io.kurrent.dbclient.SubscribeToAllOptions
import io.kurrent.dbclient.Subscription
import io.kurrent.dbclient.SubscriptionListener
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlin.uuid.toKotlinUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <EVENT : Any, EVENT_PERSISTED : Any> kurrentSubscription(
    lifecycle: SubscriptionSourceLifecycle,
    client: KurrentDBClient,
    codec: Codec<EVENT, EVENT_PERSISTED>,
    options: (Checkpointer) -> SubscribeToAllOptions,
    filter: EventFilter,
    allowedEventTypes: Set<String>,
    effectiveOptions: SubscriptionOptions,
    aggregateType: (ResolvedEvent) -> String,
): EventSubscription<EVENT, CheckpointKurrent> {
  lifecycle.ensureOpen()
  val status = MutableStateFlow<EventSubscriptionStatus>(EventSubscriptionStatus.Initialising)
  lifecycle.track(status)
  val incoming = Channel<KurrentDelivery>(effectiveOptions.maxBatchSize)
  val listener = KurrentSubscriptionListener(incoming)

  val batches =
      lifecycle.scope.produce(capacity = effectiveOptions.channelCapacity) {
        var subscription: Subscription? = null
        try {
          val activeSubscription =
              try {
                // Interruptible, so that closing the source does not wait on a server that is not
                // answering.
                runInterruptible { client.subscribeToAll(listener, options(listener)).get() }
              } catch (e: ExecutionException) {
                throw e.cause ?: e
              }
          subscription = activeSubscription
          invokeOnClose { activeSubscription.stop() }
          // Open and reading; the server says when it has caught up, among what it sends.
          status.value = EventSubscriptionStatus.CatchingUp
          while (!isClosedForSend) {
            val received = incoming.receiveCatching()
            // The server's reason for dropping the subscription ends it, after what it had sent.
            received.exceptionOrNull()?.let { throw it }
            val first = received.getOrNull() ?: break
            when (first) {
              KurrentDelivery.CaughtUp -> {
                status.value = EventSubscriptionStatus.Live
                continue
              }
              KurrentDelivery.FellBehind -> {
                status.value = EventSubscriptionStatus.CatchingUp
                continue
              }
              is KurrentDelivery.ReadThrough -> {
                send(SourceBatch(emptyList(), CheckpointKurrent(first.position)))
                continue
              }
              is KurrentDelivery.Event -> Unit
            }
            val resolvedEvents = ArrayList<ResolvedEvent>(effectiveOptions.maxBatchSize)
            resolvedEvents += first.event
            var turned: EventSubscriptionStatus? = null
            // How far the server has read: the last event it sent, or further when it says so.
            var readThrough = first.event.event.position
            while (resolvedEvents.size < effectiveOptions.maxBatchSize) {
              when (val next = incoming.tryReceive().getOrNull() ?: break) {
                is KurrentDelivery.Event -> {
                  resolvedEvents += next.event
                  readThrough = next.event.event.position
                }
                is KurrentDelivery.ReadThrough -> readThrough = next.position
                KurrentDelivery.CaughtUp -> turned = EventSubscriptionStatus.Live
                KurrentDelivery.FellBehind -> turned = EventSubscriptionStatus.CatchingUp
              }
              if (turned != null) break
            }
            // An event that cannot be decoded is never passed over, so the events before it are
            // sent and the failure then ends the subscription.
            val converted =
                ArrayList<SubscriptionEvent<EVENT, CheckpointKurrent>>(resolvedEvents.size)
            var undecodable: Exception? = null
            for (resolved in resolvedEvents) {
              val recorded = resolved.event
              if (recorded.eventType !in allowedEventTypes) continue
              if (filter.eventTypes?.contains(recorded.eventType) == false) continue
              try {
                val metadata = decodeKurrentEventMetadata(recorded.userMetadata)
                if (filter.aggregateIds?.contains(metadata.aggregateId) == false) continue
                converted +=
                    SubscriptionEvent(
                        checkpoint = CheckpointKurrent(recorded.position),
                        committedEvent =
                            CommittedEvent(
                                eventId = recorded.eventId.toKotlinUuid(),
                                aggregateType = aggregateType(resolved),
                                aggregateId = metadata.aggregateId,
                                version = recorded.revision,
                                commandId = CommandId(metadata.commandId),
                                correlationId = metadata.correlationId?.let(::CorrelationId),
                                causedBy =
                                    metadata.causedBy?.let {
                                      EventReference(
                                          aggregateType = it.aggregateType,
                                          aggregateId = it.aggregateId,
                                          eventId = it.eventId,
                                      )
                                    },
                                occurredAt = metadata.occurredAt,
                                preparedAt = metadata.preparedAt,
                                event = codec.decode(recorded.eventData)))
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                undecodable = e
                break
              }
            }
            // An event that failed to decode is not read through; the ones before it are.
            undecodable?.let {
              if (converted.isNotEmpty()) send(SourceBatch(converted))
              throw it
            }
            // Events passed over here, and the streams the server passed over itself, are read
            // all the same, and the batch says so: a subscription that resumes after it does not
            // read them again.
            val passedOver = converted.lastOrNull()?.checkpoint?.position != readThrough
            send(SourceBatch(converted, CheckpointKurrent(readThrough).takeIf { passedOver }))
            turned?.let { status.value = it }
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          logger.error(e) { "Kurrent subscription ended on a failure" }
          throw e
        } finally {
          subscription?.stop()
          incoming.close()
          status.value = EventSubscriptionStatus.Disconnected
          lifecycle.untrack(status)
        }
      }
  return EventSubscription(batches, status.asStateFlow(), awaitTermination = (batches as Job)::join)
}

/**
 * What the server's callbacks hand the reader, in the order the server made them. Catching up and
 * falling behind travel with the events and not around them: set straight onto the status, a "fell
 * behind" would be overwritten by a "caught up" from before it that was still waiting to be read,
 * and the subscription would call itself live while it was behind.
 */
internal sealed interface KurrentDelivery {
  data class Event(val event: ResolvedEvent) : KurrentDelivery

  data object CaughtUp : KurrentDelivery

  data object FellBehind : KurrentDelivery

  /** The server has read to [position] and passed over everything since the last event it sent. */
  data class ReadThrough(val position: Position) : KurrentDelivery
}

private val logger = KotlinLogging.logger("KurrentSubscription")

internal class KurrentSubscriptionListener(
    private val incoming: Channel<KurrentDelivery>,
) : SubscriptionListener(), Checkpointer {

  override fun onCheckpoint(
      subscription: Subscription?,
      position: Position?
  ): CompletableFuture<Void> {
    if (position != null) deliver(subscription, KurrentDelivery.ReadThrough(position))
    return CompletableFuture.completedFuture(null)
  }

  private val logger = KotlinLogging.logger {}

  /**
   * Blocks the client's thread until the reader has room, which is the back pressure. Once the
   * reader has gone, by cancellation or by ending, the server's side is stopped and nothing is
   * thrown back into the client.
   */
  private fun deliver(subscription: Subscription?, delivery: KurrentDelivery) {
    try {
      runBlocking { incoming.send(delivery) }
    } catch (_: CancellationException) {
      subscription?.stop()
    } catch (_: ClosedSendChannelException) {
      subscription?.stop()
    }
  }

  override fun onEvent(subscription: Subscription?, event: ResolvedEvent?) {
    if (event != null) deliver(subscription, KurrentDelivery.Event(event))
  }

  override fun onCancelled(subscription: Subscription?, exception: Throwable?) {
    // The reader sets Disconnected when it ends, after delivering what was sent before this.
    incoming.close(exception)
  }

  override fun onConfirmation(subscription: Subscription?) {
    logger.debug { "Kurrent subscription confirmed: ${subscription?.subscriptionId}" }
  }

  override fun onCaughtUp(
      subscription: Subscription?,
      caughtUpAt: Instant?,
      streamRevision: Long?,
      position: Position?
  ) = deliver(subscription, KurrentDelivery.CaughtUp)

  override fun onFellBehind(
      subscription: Subscription?,
      fellBehindAt: Instant?,
      streamRevision: Long?,
      position: Position?
  ) = deliver(subscription, KurrentDelivery.FellBehind)
}
