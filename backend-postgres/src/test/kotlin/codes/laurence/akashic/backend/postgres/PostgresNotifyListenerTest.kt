package codes.laurence.akashic.backend.postgres

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.appendAggregateEvents
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Test

class PostgresNotifyListenerTest : PostgresTestCase() {

  @Test
  fun `an append wakes the listener for its aggregate type and for everything`() {
    runBlocking {
      val listener = PostgresNotifyListener(database.connectionFactory())
      try {
        val all = listener.wakes()
        val forA = listener.wakes("AggA")
        val forB = listener.wakes("AggB")
        withTimeout(5.seconds) { listener.isListening.first { it } }
        // Connecting bumps every counter once; measure from there.
        val (all0, a0, b0) = Triple(all.value, forA.value, forB.value)

        counterEventStorePostgres(database, "AggA")
            .appendAggregateEvents(
                expectedCurrentVersion = null,
                aggregateId = "c-1",
                events = listOf(CounterEvent.Started("c", 0)))

        withTimeout(5.seconds) { forA.first { it > a0 } }
        assertThat(all.value > all0).isTrue()
        assertThat(forB.value).isEqualTo(b0)
      } finally {
        listener.close()
      }
    }
  }

  @Test
  fun `a notification on the channel from any session wakes the listener`() {
    runBlocking {
      val listener = PostgresNotifyListener(database.connectionFactory())
      try {
        val all = listener.wakes()
        withTimeout(5.seconds) { listener.isListening.first { it } }
        val before = all.value
        suspendTransaction(database) { exec("NOTIFY ${listener.channel}, 'anything'") }
        withTimeout(5.seconds) { all.first { it > before } }
      } finally {
        listener.close()
      }
    }
  }

  @Test
  fun `a table configured without a channel sends nothing and cannot be listened to`() {
    runBlocking {
      val silent = EventTableConfig(notifyChannel = null)
      val caught =
          runCatching { PostgresNotifyListener(database.connectionFactory(), silent) }
              .exceptionOrNull()
      assertThat(caught is IllegalArgumentException).isTrue()

      val listener = PostgresNotifyListener(database.connectionFactory())
      try {
        val all = listener.wakes()
        withTimeout(5.seconds) { listener.isListening.first { it } }
        val before = all.value
        counterEventStorePostgres(database, "Quiet", silent)
            .appendAggregateEvents(
                expectedCurrentVersion = null,
                aggregateId = "q-1",
                events = listOf(CounterEvent.Started("q", 0)))
        kotlinx.coroutines.delay(300)
        assertThat(all.value).isEqualTo(before)
      } finally {
        listener.close()
      }
    }
  }

  @Test
  fun `close stops listening and refuses new counters`() {
    runBlocking {
      val listener = PostgresNotifyListener(database.connectionFactory())
      listener.wakes()
      withTimeout(5.seconds) { listener.isListening.first { it } }
      listener.close()
      assertThat(listener.isListening.value).isFalse()
      assertThat(runCatching { listener.wakes() }.isFailure).isTrue()
    }
  }

  @Test
  fun `a channel name must be a plain identifier`() {
    assertThat(runCatching { EventTableConfig(notifyChannel = "bad-name") }.isFailure).isTrue()
    assertThat(runCatching { EventTableConfig(notifyChannel = "x'; drop") }.isFailure).isTrue()
    assertThat(runCatching { EventTableConfig(notifyChannel = "ok_name1") }.isSuccess).isTrue()
  }
}
