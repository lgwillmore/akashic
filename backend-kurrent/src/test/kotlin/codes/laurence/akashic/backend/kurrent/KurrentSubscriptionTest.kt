package codes.laurence.akashic.backend.kurrent

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.codec.Converter
import codes.laurence.akashic.core.event.subscription.EventFilter
import codes.laurence.akashic.core.event.subscription.EventSubscription
import codes.laurence.akashic.core.event.subscription.EventSubscriptionStatus
import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import codes.laurence.akashic.core.event.subscription.SubscriptionSourceLifecycle
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventDataP
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import io.kurrent.dbclient.Checkpointer
import io.kurrent.dbclient.KurrentDBClient
import io.kurrent.dbclient.Position
import io.kurrent.dbclient.RecordedEvent
import io.kurrent.dbclient.ResolvedEvent
import io.kurrent.dbclient.SubscribeToAllOptions
import io.kurrent.dbclient.Subscription
import io.kurrent.dbclient.SubscriptionListener
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The subscription against a client that stands in for KurrentDB, so that the server's side of it,
 * the order of its callbacks and its dropping the subscription, is the test's to decide.
 */
internal class KurrentSubscriptionTest {
  private val lifecycle = SubscriptionSourceLifecycle(Dispatchers.IO, "KurrentSubscriptionTest")
  private val listener = slot<SubscriptionListener>()
  private val server = mockk<Subscription>(relaxed = true)
  private val client =
      mockk<KurrentDBClient> {
        every { subscribeToAll(capture(listener), any<SubscribeToAllOptions>()) } returns
            CompletableFuture.completedFuture(server)
      }
  private var position = 0L

  @AfterEach
  fun close() {
    runBlocking { lifecycle.close() }
  }

  private fun subscribe(
      codec: Codec<CounterEvent, CounterEventDataP> = CounterEventSerializer
  ): EventSubscription<CounterEvent, CheckpointKurrent> =
      kurrentSubscription(
          lifecycle = lifecycle,
          client = client,
          codec = codec,
          options = { SubscribeToAllOptions.get() },
          filter = EventFilter(),
          allowedEventTypes = CounterTypeNames.events.values.toSet(),
          effectiveOptions = SubscriptionOptions(),
          aggregateType = { CounterTypeNames.aggregate })

  /**
   * The server's callbacks, once the subscription has been opened. They block as the client's do.
   */
  private suspend fun server(act: SubscriptionListener.() -> Unit) {
    withTimeout(5.seconds) { while (!listener.isCaptured) kotlinx.coroutines.delay(5) }
    withContext(Dispatchers.IO) { listener.captured.act() }
  }

  private fun started(
      name: String,
      type: String = CounterTypeNames.events.getValue(CounterEvent.Started::class),
  ): ResolvedEvent {
    val at = ++position
    val recorded =
        mockk<RecordedEvent> {
          every { eventType } returns type
          every { userMetadata } returns
              KurrentEventMetadata(
                      aggregateType = CounterTypeNames.aggregate,
                      aggregateId = name,
                      occurredAt = Clock.System.now(),
                      preparedAt = Clock.System.now(),
                      commandId = "command-$at")
                  .encode()
          every { this@mockk.position } returns Position(at, at)
          every { eventId } returns UUID.randomUUID()
          every { revision } returns 0
          every { eventData } returns
              runBlocking { CounterEventSerializer.encode(CounterEvent.Started(name, 0)) }
        }
    return mockk { every { event } returns recorded }
  }

  @Test
  fun `a subscription the server drops ends with the server's reason`() {
    runBlocking {
      val subscription = subscribe()
      val reason = IllegalStateException("leader changed")

      server {
        onEvent(server, started("before"))
        onCancelled(server, reason)
      }

      val delivered = withTimeout(5.seconds) { subscription.batches.receiveCatching() }
      assertThat(delivered.getOrNull()?.single()?.committedEvent?.aggregateId).isEqualTo("before")
      val end = withTimeout(5.seconds) { subscription.batches.receiveCatching() }
      assertThat(end.isClosed).isTrue()
      assertThat(end.exceptionOrNull()).isEqualTo(reason)
    }
  }

  @Test
  fun `a subscription that fell behind after it caught up is not live while it delivers`() {
    runBlocking {
      val subscription = subscribe()

      server {
        onCaughtUp(server, null, null, null)
        onFellBehind(server, null, null, null)
        onEvent(server, started("behind"))
      }

      withTimeout(5.seconds) { subscription.batches.receive() }
      assertThat(subscription.status.value).isEqualTo(EventSubscriptionStatus.CatchingUp)

      server { onCaughtUp(server, null, null, null) }
      withTimeout(5.seconds) { subscription.status.first { it == EventSubscriptionStatus.Live } }
    }
  }

  @Test
  fun `the events before an undecodable one are delivered, and the subscription then ends with the failure`() {
    runBlocking {
      val subscription = subscribe(FailingOnPoison)

      // The first is buffered and the second waits to be, which holds the reader while the two
      // after them arrive together and make one batch.
      server {
        onEvent(server, started("first"))
        onEvent(server, started("second"))
        onEvent(server, started("good"))
        onEvent(server, started(POISON))
      }

      val delivered = mutableListOf<String>()
      var end = withTimeout(5.seconds) { subscription.batches.receiveCatching() }
      while (!end.isClosed) {
        delivered += end.getOrThrow().map { it.committedEvent.aggregateId }
        end = withTimeout(5.seconds) { subscription.batches.receiveCatching() }
      }
      assertThat(delivered).containsExactly("first", "second", "good")
      assertThat(end.exceptionOrNull()).isNotNull()
    }
  }

  @Test
  fun `a position the server read through with nothing for the subscription is delivered as one`() {
    runBlocking {
      val subscription = subscribe()

      server { (this as Checkpointer).onCheckpoint(server, Position(40, 40)) }

      val batch = withTimeout(5.seconds) { subscription.batches.receive() }
      assertThat(batch.events).isEmpty()
      assertThat(batch.readThrough).isEqualTo(CheckpointKurrent(Position(40, 40)))
    }
  }

  @Test
  fun `events of a type the source was not given are read through, not left to be read again`() {
    runBlocking {
      val subscription = subscribe()

      server { onEvent(server, started("another's", type = "NotOurs")) }

      val batch = withTimeout(5.seconds) { subscription.batches.receive() }
      assertThat(batch.events).isEmpty()
      assertThat(batch.readThrough).isEqualTo(CheckpointKurrent(Position(1, 1)))
    }
  }

  @Test
  fun `a callback that arrives after the subscription has ended is taken quietly`() {
    runBlocking {
      val subscription = subscribe()
      server { onEvent(server, started("only")) }
      withTimeout(5.seconds) { subscription.batches.receive() }
      subscription.cancelAndJoin()

      server {
        onEvent(server, started("late"))
        onCaughtUp(server, null, null, null)
        onFellBehind(server, null, null, null)
      }
    }
  }

  /** Decodes every event but one started under the name [POISON]. */
  private object FailingOnPoison : Codec<CounterEvent, CounterEventDataP> {
    override val serializer = CounterEventSerializer.serializer
    override val converter =
        object : Converter<CounterEvent, CounterEventDataP> {
          override suspend fun toPersisted(value: CounterEvent) =
              CounterEventSerializer.converter.toPersisted(value)

          override suspend fun toDomain(value: CounterEventDataP): CounterEvent =
              CounterEventSerializer.converter.toDomain(value).also {
                check(!(it is CounterEvent.Started && it.name == POISON)) { "cannot decode" }
              }
        }
  }

  private companion object {
    const val POISON = "poison"
  }
}
