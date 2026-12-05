package codes.laurence.akashic.backend.kurrent

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isNotNull
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import codes.laurence.akashic.core.stubs.appendAggregateEvents
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * Against a running KurrentDB: a subscription to one aggregate type, in a store where another type
 * is written, is told how far the server has read past the other's events, and resuming from there
 * misses nothing of its own.
 */
internal class KurrentReadThroughTest {

  @Test
  fun `a quiet subscription is told how far a busy store has been read, and resumes from there`() {
    runBlocking {
      val client = testKurrentClient()
      val quiet = CounterTypeNames.copy(aggregate = "Quiet-${Uuid.random()}")
      val busy = CounterTypeNames.copy(aggregate = "Busy-${Uuid.random()}")
      val source =
          AggregateEventSubscriptionSourceKurrent(
              quiet,
              client,
              CounterEventSerializer,
              KurrentSubscriptionConfig(readThroughInterval = 1))
      try {
        val quietStore = AggregateEventStoreKurrent(quiet, client, CounterEventSerializer)
        val busyStore = AggregateEventStoreKurrent(busy, client, CounterEventSerializer)
        quietStore.appendAggregateEvents(null, "first", listOf(CounterEvent.Started("first", 0)))
        busyStore.appendAggregateEvents(
            null, "noise", List(4 * KURRENT_FILTER_WINDOW) { CounterEvent.Started("noise", it) })

        // Read to the end of the store: the quiet type's event, and then positions past the noise.
        val reading = source.subscribeToEvents(SubscriptionStart.FromBeginning)
        var readThrough: CheckpointKurrent? = null
        val first = reading.receiveEvents()
        withTimeout(10.seconds) {
          while (readThrough == null || readThrough!!.position <= first.checkpoint.position) {
            readThrough = reading.batches.receive().readThrough ?: readThrough
          }
        }
        reading.cancelAndJoin()
        assertThat(readThrough).isNotNull()

        quietStore.appendAggregateEvents(null, "second", listOf(CounterEvent.Started("second", 0)))
        val resumed = source.subscribeToEvents(SubscriptionStart.AfterCheckpoint(readThrough!!))
        val delivered = withTimeout(10.seconds) { resumed.receiveEvents() }

        assertThat(delivered.map { it.committedEvent.aggregateId }).containsExactly("second")
      } finally {
        source.close()
        client.shutdown()
      }
    }
  }
}
