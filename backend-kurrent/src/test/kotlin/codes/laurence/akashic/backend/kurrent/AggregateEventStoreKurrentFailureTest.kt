package codes.laurence.akashic.backend.kurrent

import assertk.assertThat
import assertk.assertions.isInstanceOf
import codes.laurence.akashic.core.aggregate.CommandId
import codes.laurence.akashic.core.event.ProposedEvent
import codes.laurence.akashic.core.event.store.AppendResult
import codes.laurence.akashic.core.event.store.EventAppendPreparer
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import io.kurrent.dbclient.AppendToStreamOptions
import io.kurrent.dbclient.EventData
import io.kurrent.dbclient.KurrentDBClient
import io.kurrent.dbclient.WriteResult
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** Failures of the client itself, which a running KurrentDB does not give on demand. */
internal class AggregateEventStoreKurrentFailureTest {

  @Test
  fun `a request the client cancelled has unknown outcome, and is not the caller's cancellation`() {
    runBlocking {
      val cancelled = CompletableFuture<WriteResult>().apply { cancel(true) }
      val client =
          mockk<KurrentDBClient> {
            every {
              appendToStream(any<String>(), any<AppendToStreamOptions>(), *anyVararg<EventData>())
            } returns cancelled
          }
      val store = AggregateEventStoreKurrent(CounterTypeNames, client, CounterEventSerializer)
      val prepared =
          EventAppendPreparer(CounterTypeNames, CounterEventSerializer)
              .prepare(
                  "counter",
                  null,
                  commandId = CommandId(Uuid.random().toString()),
                  occurredAt = Clock.System.now(),
                  events = listOf(ProposedEvent(CounterEvent.Started("counter", 0))))

      assertThat(store.append(prepared)).isInstanceOf(AppendResult.Failure.OutcomeUnknown::class)
    }
  }
}
