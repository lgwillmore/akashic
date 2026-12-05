package codes.laurence.akashic.backend.kurrent

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import codes.laurence.akashic.core.event.store.AppendResult
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import codes.laurence.akashic.core.stubs.appendAggregateEvents
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test

/**
 * Against a running KurrentDB: writers append to many streams of one aggregate type at once while a
 * subscription that started before them reads. Every committed event is delivered once, and the
 * checkpoints it is delivered under only go forward, which is what resuming after one rests on.
 */
internal class KurrentSubscriptionUnderConcurrencyTest {

  @Test
  fun `a subscription misses no event appended concurrently, and its checkpoints only go forward`() {
    runBlocking {
      val client = testKurrentClient()
      val types = CounterTypeNames.copy(aggregate = "Concurrent-${Uuid.random()}")
      val source = AggregateEventSubscriptionSourceKurrent(types, client, CounterEventSerializer)
      try {
        val subscription = source.subscribeToEvents(SubscriptionStart.FromBeginning)
        val store = AggregateEventStoreKurrent(types, client, CounterEventSerializer)

        val committed = coroutineScope {
          (0 until WRITERS)
              .map { writer ->
                async(Dispatchers.IO) {
                  (0 until ROUNDS).flatMap { round ->
                    val events =
                        List(if (round % 4 == writer % 4) LONG_BATCH else 1) {
                          CounterEvent.Started("w$writer", it)
                        }
                    val result =
                        store.appendAggregateEvents(
                            expectedCurrentVersion = null,
                            aggregateId = "w$writer-r$round",
                            events = events)
                    (result as AppendResult.Committed).events.map { it.eventId.toString() }
                  }
                }
              }
              .awaitAll()
              .flatten()
              .toSet()
        }

        val delivered = mutableListOf<String>()
        val checkpoints = mutableListOf<CheckpointKurrent>()
        withTimeoutOrNull(30.seconds) {
          while (delivered.size < committed.size) {
            for (event in subscription.batches.receive()) {
              delivered += event.committedEvent.eventId.toString()
              checkpoints += event.checkpoint
            }
          }
        }
        subscription.batches.cancel()

        assertThat(committed - delivered.toSet(), "committed and never delivered").isEmpty()
        assertThat(delivered.size, "delivered, each once").isEqualTo(committed.size)
        val backwards =
            checkpoints.zipWithNext().count { (earlier, later) ->
              later.position <= earlier.position
            }
        assertThat(backwards, "checkpoints not after the one before").isEqualTo(0)
      } finally {
        source.close()
        client.shutdown()
      }
    }
  }

  private companion object {
    const val WRITERS = 8
    const val ROUNDS = 24
    const val LONG_BATCH = 50
  }
}
