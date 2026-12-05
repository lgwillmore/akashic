package codes.laurence.akashic.backend.postgres

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import codes.laurence.akashic.core.event.EventTypeNames
import codes.laurence.akashic.core.event.store.AppendResult
import codes.laurence.akashic.core.event.subscription.EventSubscription
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import codes.laurence.akashic.core.stubs.appendAggregateEvents
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test

/**
 * A subscriber reads rows with an id past the last it saw, so it is right only if ids become
 * visible in order. Here writers on connections of their own append to many aggregates of one table
 * at once, while a subscription that started before them reads as fast as it can. A long append
 * takes its first id and commits late; a short one that starts after it takes a later id and, were
 * appends not serialized, would commit first, and the subscriber would read past the long append's
 * rows and never return to them. Every committed event must be delivered, once, in id order.
 *
 * With the append lock taken out of [AggregateEventStorePostgres.append] this test fails, with
 * events missing.
 */
class AppendOrderUnderConcurrencyTest : PostgresTestCase() {

  @Test
  fun `a polling subscription misses no event appended concurrently`() {
    runBlocking {
      val source =
          GlobalEventSubscriptionSourcePostgresPolling(
              database,
              CounterEventSerializer,
              EventTypeNames.Global(CounterTypeNames.events),
              PostgresPollingConfig(pollInterval = 1.milliseconds))
      try {
        missesNothing(source.subscribeToEvents(SubscriptionStart.FromBeginning))
      } finally {
        source.close()
      }
    }
  }

  @Test
  fun `a notified subscription misses no event appended concurrently`() {
    runBlocking {
      val listener = PostgresNotifyListener(database.connectionFactory())
      val source =
          GlobalEventSubscriptionSourcePostgresNotify(
              database,
              CounterEventSerializer,
              EventTypeNames.Global(CounterTypeNames.events),
              listener,
              // Longer than the test waits, so nothing missed is put right by the fallback poll.
              PostgresNotifyConfig(fallbackPollInterval = 120.seconds))
      try {
        withTimeout(5.seconds) { listener.isListening.first { it } }
        missesNothing(source.subscribeToEvents(SubscriptionStart.FromBeginning))
      } finally {
        source.close()
        listener.close()
      }
    }
  }

  private suspend fun missesNothing(subscription: EventSubscription<CounterEvent, *>) {
    val committed = appendConcurrently()

    val delivered = mutableListOf<String>()
    // A missed event is never delivered, so the wait ends by time and the difference names it.
    withTimeoutOrNull(20.seconds) {
      while (delivered.size < committed.size) {
        delivered += subscription.batches.receive().map { it.committedEvent.eventId.toString() }
      }
    }
    subscription.batches.cancel()

    assertThat(committed - delivered.toSet(), "committed and never delivered").isEmpty()
    assertThat(delivered.size, "delivered, each once").isEqualTo(committed.size)
  }

  /**
   * [WRITERS] writers, each on a pool of its own so that none waits for another's connection,
   * append in turn a long batch and then short ones, to aggregates of their own. Returns the id of
   * every event committed.
   */
  private suspend fun appendConcurrently(): Set<String> {
    val pools = List(WRITERS) { r2dbcPostgres() }
    try {
      return coroutineScope {
        pools
            .mapIndexed { writer, pool ->
              async(Dispatchers.IO) {
                val store = counterEventStorePostgres(pool, "Order$writer")
                (0 until ROUNDS).flatMap { round ->
                  val long = round % SHORT_PER_LONG == writer % SHORT_PER_LONG
                  val events =
                      List(if (long) LONG_BATCH else 1) { CounterEvent.Started("w$writer", it) }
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
    } finally {
      withContext(Dispatchers.IO) { pools.forEach { it.closePool() } }
    }
  }

  private companion object {
    const val WRITERS = 8
    const val ROUNDS = 40
    const val SHORT_PER_LONG = 4
    const val LONG_BATCH = 150
  }
}
