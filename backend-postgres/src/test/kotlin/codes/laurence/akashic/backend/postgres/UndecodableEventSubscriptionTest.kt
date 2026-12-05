package codes.laurence.akashic.backend.postgres

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.codec.Converter
import codes.laurence.akashic.core.event.EventTypeNames
import codes.laurence.akashic.core.event.subscription.EventSubscriptionStatus
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventDataP
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import codes.laurence.akashic.core.stubs.appendAggregateEvents
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * An event that cannot be decoded is never passed over. The subscription delivers what came before
 * it and then ends with the failure, so that whoever runs it sees one: it does not stay Live,
 * delivering nothing.
 */
class UndecodableEventSubscriptionTest : PostgresTestCase() {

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

  private fun source() =
      GlobalEventSubscriptionSourcePostgresPolling(
          database, FailingOnPoison, EventTypeNames.Global(CounterTypeNames.events))

  private suspend fun append(aggregateId: String, name: String) {
    counterEventStorePostgres(database, "Undecodable")
        .appendAggregateEvents(
            expectedCurrentVersion = null,
            aggregateId = aggregateId,
            events = listOf(CounterEvent.Started(name, 0)))
  }

  @Test
  fun `the events before an undecodable one are delivered, and the subscription then ends with the failure`() {
    runBlocking {
      append("good", "good")
      append("bad", POISON)
      val source = source()
      try {
        val subscription = source.subscribeToEvents(SubscriptionStart.FromBeginning)

        val first = withTimeout(5.seconds) { subscription.batches.receiveCatching() }
        assertThat(first.getOrNull()?.single()?.committedEvent?.aggregateId).isEqualTo("good")
        val end = withTimeout(5.seconds) { subscription.batches.receiveCatching() }
        assertThat(end.isClosed).isTrue()
        assertThat(end.exceptionOrNull()).isNotNull()
        withTimeout(5.seconds) {
          subscription.status.first { it == EventSubscriptionStatus.Disconnected }
        }
      } finally {
        source.close()
      }
    }
  }

  @Test
  fun `a live subscription that meets an undecodable event does not stay live`() {
    runBlocking {
      val source = source()
      try {
        val subscription = source.subscribeToEvents(SubscriptionStart.FromBeginning)
        withTimeout(5.seconds) { subscription.status.first { it == EventSubscriptionStatus.Live } }

        append("bad", POISON)

        withTimeout(5.seconds) {
          subscription.status.first { it == EventSubscriptionStatus.Disconnected }
        }
        assertThat(subscription.batches.receiveCatching().exceptionOrNull()).isNotNull()
      } finally {
        source.close()
      }
    }
  }

  private companion object {
    const val POISON = "poison"
  }
}
