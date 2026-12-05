package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.event.subscription.EventFilter
import codes.laurence.akashic.core.event.subscription.EventSubscription
import codes.laurence.akashic.core.event.subscription.EventSubscriptionStatus
import codes.laurence.akashic.core.event.subscription.SourceBatch
import codes.laurence.akashic.core.event.subscription.SubscriptionEvent
import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import codes.laurence.akashic.core.event.subscription.SubscriptionSourceLifecycle
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import io.github.oshai.kotlinlogging.KLogger
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * How a subscription waits once it has read everything committed so far. [mark] is taken before
 * each read so a wake-up that arrives during the read is not lost.
 */
internal interface IdleStrategy {
  fun mark(): Long

  suspend fun awaitMore(mark: Long)
}

/** Sleeps a fixed interval between empty reads. */
internal class PollingIdle(private val pollInterval: Duration) : IdleStrategy {
  override fun mark() = 0L

  override suspend fun awaitMore(mark: Long) = delay(pollInterval)
}

/** Wakes when [wakes] changes, or after [fallbackPollInterval] without a change. */
internal class NotifyIdle(
    private val wakes: StateFlow<Long>,
    private val fallbackPollInterval: Duration,
) : IdleStrategy {
  override fun mark() = wakes.value

  override suspend fun awaitMore(mark: Long) {
    withTimeoutOrNull(fallbackPollInterval) { wakes.first { it != mark } }
  }
}

/**
 * The read loop every PostgreSQL subscription source runs: find the start position, then read pages
 * of rows after it in id order, decode them outside the transaction, and send each non-empty page.
 * [scope] narrows the rows to one aggregate type; null reads the whole table.
 */
internal class PostgresSubscriptionLoop<EVENT : Any>(
    private val database: R2dbcDatabase,
    private val eventsTable: Events,
    private val codec: Codec<EVENT, *>,
    private val scope: Op<Boolean>?,
    private val lifecycle: SubscriptionSourceLifecycle,
    private val logger: KLogger,
) {

  fun subscribe(
      start: SubscriptionStart<CheckpointLong>,
      filter: EventFilter,
      options: SubscriptionOptions,
      idle: IdleStrategy,
  ): EventSubscription<EVENT, CheckpointLong> {
    lifecycle.ensureOpen()
    val status = MutableStateFlow<EventSubscriptionStatus>(EventSubscriptionStatus.Initialising)
    lifecycle.track(status)
    val channel =
        lifecycle.scope.produce(capacity = options.channelCapacity) {
          try {
            var lastPosition =
                when (start) {
                  is SubscriptionStart.FromBeginning -> 0L
                  is SubscriptionStart.AfterCheckpoint -> start.checkpoint.id
                  is SubscriptionStart.Live -> headPosition()
                }
            status.value =
                if (start is SubscriptionStart.Live) EventSubscriptionStatus.Live
                else EventSubscriptionStatus.CatchingUp

            while (!isClosedForSend) {
              val mark = idle.mark()
              val scanned = readPage(lastPosition, filter, options.maxBatchSize)
              // Decode outside the transaction: the codec may suspend on I/O. An event that cannot
              // be decoded is never passed over, so the events before it in the page are sent and
              // the failure then ends the subscription.
              val batch = ArrayList<SubscriptionEvent<EVENT, CheckpointLong>>(scanned.size)
              var undecodable: Exception? = null
              for (stored in scanned) {
                try {
                  batch +=
                      SubscriptionEvent(
                          checkpoint = CheckpointLong(stored.id),
                          committedEvent = stored.toCommittedEvent(codec))
                } catch (e: CancellationException) {
                  throw e
                } catch (e: Exception) {
                  undecodable = e
                  break
                }
              }
              if (batch.isNotEmpty()) {
                status.value = EventSubscriptionStatus.CatchingUp
                send(SourceBatch(batch))
                lastPosition = batch.last().checkpoint.id
              }
              undecodable?.let { throw it }
              if (batch.isEmpty()) {
                status.value = EventSubscriptionStatus.Live
                idle.awaitMore(mark)
              }
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // A read or a decode that fails ends the subscription with its cause, as the other
            // backends' do, so whoever runs it sees the failure and decides when to come back. A
            // subscription that slept and read again here would stay Live while delivering nothing.
            logger.error(e) { "Subscription ended: reading or decoding events failed" }
            throw e
          } finally {
            status.value = EventSubscriptionStatus.Disconnected
            lifecycle.untrack(status)
          }
        }
    return EventSubscription(
        channel, status.asStateFlow(), awaitTermination = (channel as Job)::join)
  }

  private suspend fun headPosition(): Long =
      suspendTransaction(database) {
        eventsTable
            .selectAll()
            .apply { scope?.let { where { it } } }
            .orderBy(eventsTable.id, SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.get(eventsTable.id)
            ?.value ?: 0L
      }

  private suspend fun readPage(after: Long, filter: EventFilter, limit: Int): List<StoredEvent> =
      suspendTransaction(database) {
        eventsTable
            .selectAll()
            .where {
              var op: Op<Boolean> = eventsTable.id greater after
              scope?.let { op = op and it }
              filter.aggregateIds?.let { ids -> op = op and (eventsTable.aggregateId inList ids) }
              filter.eventTypes?.let { types -> op = op and (eventsTable.eventType inList types) }
              op
            }
            .orderBy(eventsTable.id, SortOrder.ASC)
            .limit(limit)
            .map(eventsTable::storedEvent)
            .toList()
      }
}
