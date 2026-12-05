package codes.laurence.akashic.backend.postgres

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThan
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import codes.laurence.akashic.core.stubs.appendAggregateEvents
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * The fallback poll is set far longer than the test timeout, so delivery inside the timeout proves
 * the notification, not the fallback, woke the subscription.
 */
class PostgresNotifySubscriptionTest : PostgresTestCase() {

  private val config = PostgresNotifyConfig(fallbackPollInterval = 60.seconds)

  @Test
  fun `an aggregate subscription is woken by an append to its aggregate type`() {
    runBlocking {
      val listener = PostgresNotifyListener(database.connectionFactory())
      val types = CounterTypeNames.copy(aggregate = "NotifyA")
      val source =
          AggregateEventSubscriptionSourcePostgresNotify(
              types, database, CounterEventSerializer, listener, config)
      try {
        val subscription = source.subscribeToEvents(SubscriptionStart.FromBeginning)
        withTimeout(5.seconds) { listener.isListening.first { it } }
        // Let the subscription finish its first, empty read and start waiting.
        withTimeout(5.seconds) {
          subscription.status.first {
            it is codes.laurence.akashic.core.event.subscription.EventSubscriptionStatus.Live
          }
        }

        val started = TimeSource.Monotonic.markNow()
        AggregateEventStorePostgres(types, database, CounterEventSerializer)
            .appendAggregateEvents(
                expectedCurrentVersion = null,
                aggregateId = "n-1",
                events = listOf(CounterEvent.Started("n", 0)))
        val batch = withTimeout(5.seconds) { subscription.batches.receive() }
        val elapsed = started.elapsedNow()

        assertThat(batch.single().committedEvent.aggregateId).isEqualTo("n-1")
        assertThat(elapsed).isLessThan(5.seconds)
        subscription.batches.cancel()
      } finally {
        source.close()
        listener.close()
      }
    }
  }

  @Test
  fun `a global subscription is woken by an append to any aggregate type`() {
    runBlocking {
      val listener = PostgresNotifyListener(database.connectionFactory())
      val source =
          GlobalEventSubscriptionSourcePostgresNotify(
              database,
              CounterEventSerializer,
              codes.laurence.akashic.core.event.EventTypeNames.Global(CounterTypeNames.events),
              listener,
              config)
      try {
        val subscription = source.subscribeToEvents(SubscriptionStart.FromBeginning)
        withTimeout(5.seconds) { listener.isListening.first { it } }
        withTimeout(5.seconds) {
          subscription.status.first {
            it is codes.laurence.akashic.core.event.subscription.EventSubscriptionStatus.Live
          }
        }

        counterEventStorePostgres(database, "NotifyG")
            .appendAggregateEvents(
                expectedCurrentVersion = null,
                aggregateId = "g-1",
                events = listOf(CounterEvent.Started("g", 0)))
        val batch = withTimeout(5.seconds) { subscription.batches.receive() }

        assertThat(batch.single().committedEvent.aggregateId).isEqualTo("g-1")
        subscription.batches.cancel()
      } finally {
        source.close()
        listener.close()
      }
    }
  }

  @Test
  fun `a listener on another channel is rejected`() {
    val other = EventTableConfig(notifyChannel = "other_channel")
    val listener = PostgresNotifyListener(database.connectionFactory(), other)
    val failure = runCatching {
      EventSubscriptionProviderPostgresNotify(database, listener, config, EventTableConfig())
    }
    assertThat(failure.isFailure).isEqualTo(true)
  }
}
