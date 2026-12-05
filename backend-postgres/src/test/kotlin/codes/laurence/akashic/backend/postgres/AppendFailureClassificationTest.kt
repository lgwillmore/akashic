package codes.laurence.akashic.backend.postgres

import assertk.assertThat
import assertk.assertions.isEqualTo
import codes.laurence.akashic.core.aggregate.CommandId
import codes.laurence.akashic.core.event.ProposedEvent
import codes.laurence.akashic.core.event.store.AppendResult
import codes.laurence.akashic.core.event.store.EventAppendPreparer
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import java.sql.SQLException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class AppendFailureClassificationTest {
  private val prepared = runBlocking {
    EventAppendPreparer(CounterTypeNames, CounterEventSerializer)
        .prepare(
            "counter",
            null,
            commandId = CommandId(Uuid.random().toString()),
            occurredAt = Clock.System.now(),
            events = listOf(ProposedEvent(CounterEvent.Started("counter", 0))))
  }

  @Test
  fun `connection failure before transaction is definitely not committed`() {
    val cause = SQLException("connection unavailable", "08001")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = false, prepared))
        .isEqualTo(AppendResult.Failure.NotCommitted(cause))
  }

  @Test
  fun `connection failure while committing has unknown outcome`() {
    val cause = SQLException("connection lost", "08006")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared))
        .isEqualTo(AppendResult.Failure.OutcomeUnknown(prepared, cause))
  }

  @Test
  fun `transaction rollback is definitely not committed`() {
    val cause = SQLException("serialization failure", "40001")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared))
        .isEqualTo(AppendResult.Failure.NotCommitted(cause))
  }

  @Test
  fun `statement completion unknown remains indeterminate`() {
    val cause = SQLException("completion unknown", "40003")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared))
        .isEqualTo(AppendResult.Failure.OutcomeUnknown(prepared, cause))
  }

  @Test
  fun `statement completion unknown before commit is definitely not committed`() {
    val cause = SQLException("statement completion unknown", "40003")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = false, prepared))
        .isEqualTo(AppendResult.Failure.NotCommitted(cause))
  }

  @Test
  fun `non operational SQL error remains unexpected`() {
    val cause = SQLException("invalid data", "22000")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared))
        .isEqualTo(null)
  }

  @Test
  fun `a server or resource failure once the transaction body has run has unknown outcome`() {
    // A commit whose acknowledgement was lost is retried, and the retry can fail with the server
    // starting up, shutting down or out of connections. The first commit may still stand.
    for (state in listOf("57P03", "57P01", "53300", "58030", "XX000")) {
      val cause = SQLException("server failure", state)

      assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared), state)
          .isEqualTo(AppendResult.Failure.OutcomeUnknown(prepared, cause))
    }
  }

  @Test
  fun `a failure with no SQL state once the transaction body has run has unknown outcome`() {
    val cause = IllegalStateException("timed out acquiring a connection")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared))
        .isEqualTo(AppendResult.Failure.OutcomeUnknown(prepared, cause))
  }

  @Test
  fun `a server failure before the transaction body has run remains unexpected`() {
    val cause = SQLException("starting up", "57P03")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = false, prepared))
        .isEqualTo(null)
  }

  @Test
  fun `a cancellation is never an append outcome`() {
    val cause = kotlinx.coroutines.CancellationException("caller gone")

    assertThat(cause.classifyAppendFailure(transactionBodyCompleted = true, prepared))
        .isEqualTo(null)
  }
}
