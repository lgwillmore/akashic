package codes.laurence.akashic.core.event.subscription

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.checkpoint.CheckpointStore
import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.committed
import codes.laurence.akashic.core.stubs.counterEventStartedFixture
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class SubscriptionRunnerTest {

  @Test
  fun `runner can stop and restart before being closed`() {
    runBlocking {
      val source = ControllableSource()
      val runner = runner(source)

      runner.start()
      val firstSubscription = source.awaitSubscription()
      assertThat(runner.isRunning).isTrue()

      runner.stop()
      runner.stop()
      assertThat(firstSubscription.batches.receiveCatching().isClosed).isTrue()
      assertThat(runner.state.value).isEqualTo(SubscriptionRunnerState.Stopped)

      runner.start()
      source.awaitSubscription()
      assertThat(runner.isRunning).isTrue()

      runner.close()
      runner.close()
      assertThat(runner.isClosed).isTrue()

      val failure = checkNotNull(runCatching { runner.start() }.exceptionOrNull())
      assertThat(failure).isInstanceOf(IllegalStateException::class)
    }
  }

  @Test
  fun `starting an active runner is rejected`() {
    runBlocking {
      val source = ControllableSource()
      val runner = runner(source)
      runner.start()
      source.awaitSubscription()

      val failure = checkNotNull(runCatching { runner.start() }.exceptionOrNull())

      assertThat(failure).isInstanceOf(IllegalStateException::class)
      runner.close()
    }
  }

  @Test
  fun `stopping during subscriber callback cancels it without saving checkpoint`() {
    runBlocking {
      val source = ControllableSource()
      val callbackStarted = CompletableDeferred<Unit>()
      val callbackCancelled = CompletableDeferred<Unit>()
      val checkpointStore = RecordingCheckpointStore()
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Auto("cancelling-subscriber")

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              callbackStarted.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                callbackCancelled.complete(Unit)
              }
            }
          }
      val runner =
          SubscriptionRunner(
              source,
              subscriber,
              checkpointStore,
              SingleInstanceSubscriptionOwnership,
              reconnectDelay = 10.milliseconds)

      runner.start()
      source.awaitSubscription().batches.send(batch(1))
      withTimeout(1_000) { callbackStarted.await() }

      runner.stop()

      withTimeout(1_000) { callbackCancelled.await() }
      assertThat(checkpointStore.saved).isEmpty()
      assertThat(runner.isRunning).isFalse()
      runner.close()
    }
  }

  @Test
  fun `a position the source read through with no events is saved, and the subscriber is not called`() {
    runBlocking {
      val source = ControllableSource()
      val checkpointStore = RecordingCheckpointStore()
      val preceding = mutableListOf<CheckpointLong?>()
      val handled = CompletableDeferred<Unit>()
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Auto("read-through")

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              preceding += events.precedingCheckpoint
              if (preceding.size == 2) handled.complete(Unit)
            }
          }
      val runner =
          SubscriptionRunner(
              source, subscriber, checkpointStore, SingleInstanceSubscriptionOwnership)

      runner.start()
      val batches = source.awaitSubscription().batches
      // An event at 1 with the source read on to 5, nothing at all up to 9, then an event at 10.
      batches.send(SourceBatch(batch(1).events, readThrough = CheckpointLong(5)))
      batches.send(SourceBatch(emptyList(), readThrough = CheckpointLong(9)))
      batches.send(batch(10))
      withTimeout(1_000) { handled.await() }
      runner.close()

      assertThat(checkpointStore.saved)
          .containsExactly(CheckpointLong(5), CheckpointLong(9), CheckpointLong(10))
      assertThat(preceding).containsExactly(null, CheckpointLong(9))
    }
  }

  @Test
  fun `a subscriber that keeps its own checkpoint is told what the source read through`() {
    runBlocking {
      val source = ControllableSource()
      val checkpointStore = RecordingCheckpointStore()
      val told = CompletableDeferred<CheckpointLong>()
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Manual<CheckpointLong>(null)

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) =
                Unit

            override suspend fun onReadThrough(checkpoint: CheckpointLong) {
              told.complete(checkpoint)
            }
          }
      val runner =
          SubscriptionRunner(
              source, subscriber, checkpointStore, SingleInstanceSubscriptionOwnership)

      runner.start()
      source
          .awaitSubscription()
          .batches
          .send(SourceBatch(emptyList(), readThrough = CheckpointLong(9)))

      assertThat(withTimeout(1_000) { told.await() }).isEqualTo(CheckpointLong(9))
      runner.close()
      assertThat(checkpointStore.saved).isEmpty()
    }
  }

  @Test
  fun `checkpoint save failure reconnects from previous durable checkpoint`() {
    runBlocking {
      val eventBatch = batch(1)
      val source = ReplayingSource(eventBatch)
      val checkpointStore =
          RecordingCheckpointStore(failFirstSave = true, loaded = CheckpointLong(0))
      val preceding = mutableListOf<CheckpointLong?>()
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Auto("retrying-subscriber")

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              preceding += events.precedingCheckpoint
            }
          }
      val runner =
          SubscriptionRunner(
              source,
              subscriber,
              checkpointStore,
              SingleInstanceSubscriptionOwnership,
              reconnectDelay = 10.milliseconds)

      runner.start()
      try {
        withTimeout(1_000) { checkpointStore.checkpointSaved.await() }
      } finally {
        runner.close()
      }

      assertThat(source.starts)
          .containsExactly(
              SubscriptionStart.AfterCheckpoint(CheckpointLong(0)),
              SubscriptionStart.AfterCheckpoint(CheckpointLong(0)))
      assertThat(checkpointStore.saved).containsExactly(CheckpointLong(1))
      assertThat(preceding).containsExactly(CheckpointLong(0), CheckpointLong(0))
    }
  }

  @Test
  fun `a manual subscriber is resubscribed after the last batch it handled, not from where it began`() {
    runBlocking {
      val starts = mutableListOf<SubscriptionStart<CheckpointLong>>()
      // Serves the batches after wherever it is started from, one event each, up to the third.
      val source =
          object : EventSubscriptionSource<CounterEvent, CheckpointLong> {
            override val isClosed = false

            override fun subscribeToEvents(
                start: SubscriptionStart<CheckpointLong>,
                filter: EventFilter,
                options: SubscriptionOptions?,
            ): EventSubscription<CounterEvent, CheckpointLong> {
              starts += start
              val after = (start as SubscriptionStart.AfterCheckpoint).checkpoint.id
              val batches = Channel<SourceBatch<CounterEvent, CheckpointLong>>(3)
              for (id in (after + 1)..3) batches.trySend(batch(id)).getOrThrow()
              return EventSubscription(
                  batches, MutableStateFlow(EventSubscriptionStatus.CatchingUp))
            }

            override suspend fun close() {}
          }
      val handled = mutableListOf<Long>()
      val preceding = mutableListOf<CheckpointLong?>()
      val third = CompletableDeferred<Unit>()
      var failed = false
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Manual(CheckpointLong(0))

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              val id = events.last().checkpoint.id
              if (id == 2L && !failed) {
                failed = true
                error("handling failed")
              }
              handled += id
              preceding += events.precedingCheckpoint
              if (id == 3L) third.complete(Unit)
            }
          }
      val runner =
          SubscriptionRunner(
              source,
              subscriber,
              RecordingCheckpointStore(),
              SingleInstanceSubscriptionOwnership,
              reconnectDelay = 10.milliseconds)

      runner.start()
      try {
        withTimeout(2_000) { third.await() }
      } finally {
        runner.close()
      }

      assertThat(starts)
          .containsExactly(
              SubscriptionStart.AfterCheckpoint(CheckpointLong(0)),
              SubscriptionStart.AfterCheckpoint(CheckpointLong(1)))
      assertThat(handled).containsExactly(1L, 2L, 3L)
      assertThat(preceding).containsExactly(CheckpointLong(0), CheckpointLong(1), CheckpointLong(2))
    }
  }

  @Test
  fun `a manual subscriber stopped and started again carries on after the last batch it handled`() {
    runBlocking {
      val starts = mutableListOf<SubscriptionStart<CheckpointLong>>()
      val source =
          object : EventSubscriptionSource<CounterEvent, CheckpointLong> {
            override val isClosed = false

            override fun subscribeToEvents(
                start: SubscriptionStart<CheckpointLong>,
                filter: EventFilter,
                options: SubscriptionOptions?,
            ): EventSubscription<CounterEvent, CheckpointLong> {
              starts += start
              val after = (start as SubscriptionStart.AfterCheckpoint).checkpoint.id
              val batches = Channel<SourceBatch<CounterEvent, CheckpointLong>>(1)
              if (after == 0L) batches.trySend(batch(1)).getOrThrow()
              return EventSubscription(
                  batches, MutableStateFlow(EventSubscriptionStatus.CatchingUp))
            }

            override suspend fun close() {}
          }
      val first = CompletableDeferred<Unit>()
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Manual(CheckpointLong(0))

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              first.complete(Unit)
            }
          }
      val runner =
          SubscriptionRunner(
              source, subscriber, RecordingCheckpointStore(), SingleInstanceSubscriptionOwnership)

      runner.start()
      withTimeout(2_000) { first.await() }
      runner.stop()
      runner.start()
      withTimeout(2_000) { while (starts.size < 2) delay(5) }
      runner.close()

      assertThat(starts)
          .containsExactly(
              SubscriptionStart.AfterCheckpoint(CheckpointLong(0)),
              SubscriptionStart.AfterCheckpoint(CheckpointLong(1)))
    }
  }

  @Test
  fun `a runner closed while it is being stopped stays closed`() {
    runBlocking(Dispatchers.Default) {
      repeat(300) {
        val runner =
            SubscriptionRunner(
                ReplayingSource(batch(1)),
                object : EventSubscriber<CounterEvent, CheckpointLong> {
                  override val checkpointing = CheckpointingPolicy.Manual(CheckpointLong(0))

                  override suspend fun onEvents(
                      events: SubscriptionBatch<CounterEvent, CheckpointLong>
                  ) {}
                },
                RecordingCheckpointStore(),
                SingleInstanceSubscriptionOwnership)
        runner.start()
        val stopping = launch { runner.stop() }
        val closing = launch { runner.close() }
        stopping.join()
        closing.join()

        assertThat(runner.isClosed).isTrue()
      }
    }
  }

  @Test
  fun `a renewal that never answers is a lease lost, and the runner gives it up and acquires again`() {
    runBlocking {
      val acquired = Channel<Unit>(Channel.UNLIMITED)
      val released = Channel<Unit>(Channel.UNLIMITED)
      val ownership = SubscriptionOwnership {
        acquired.trySend(Unit)
        object : SubscriptionLease {
          override val renewalInterval = 20.milliseconds

          override suspend fun renew() = awaitCancellation()

          override suspend fun release() {
            released.trySend(Unit)
          }
        }
      }
      val runner =
          SubscriptionRunner(
              ReplayingSource(batch(1)),
              object : EventSubscriber<CounterEvent, CheckpointLong> {
                override val checkpointing = CheckpointingPolicy.Auto("hung-renewal")

                override suspend fun onEvents(
                    events: SubscriptionBatch<CounterEvent, CheckpointLong>
                ) {}
              },
              RecordingCheckpointStore(loaded = CheckpointLong(0)),
              ownership,
              reconnectDelay = 10.milliseconds)

      runner.start()
      try {
        withTimeout(2_000) {
          acquired.receive()
          released.receive()
          acquired.receive()
        }
      } finally {
        runner.close()
      }
    }
  }

  @Test
  fun `a checkpoint is saved under the lease's fence, and a refused save gives the lease up`() {
    runBlocking {
      val fence = object : LeaseFence {}
      val fences = mutableListOf<LeaseFence?>()
      val released = CompletableDeferred<Unit>()
      val checkpointStore =
          object : CheckpointStore<CheckpointLong> {
            override suspend fun save(id: String, checkpoint: CheckpointLong) =
                error("saved with no fence")

            override suspend fun save(id: String, checkpoint: CheckpointLong, fence: LeaseFence?) {
              fences += fence
              throw SubscriptionOwnershipLostException("another runner owns $id")
            }

            override suspend fun load(id: String): CheckpointLong? = null

            override suspend fun delete(id: String) {}
          }
      val ownership = SubscriptionOwnership {
        object : SubscriptionLease {
          override val renewalInterval = null
          override val fence = fence

          override suspend fun renew() {}

          override suspend fun release() {
            released.complete(Unit)
          }
        }
      }
      val runner =
          SubscriptionRunner(
              ReplayingSource(batch(1)),
              object : EventSubscriber<CounterEvent, CheckpointLong> {
                override val checkpointing = CheckpointingPolicy.Auto("fenced")

                override suspend fun onEvents(
                    events: SubscriptionBatch<CounterEvent, CheckpointLong>
                ) {}
              },
              checkpointStore,
              ownership,
              reconnectDelay = 10.seconds)

      runner.start()
      try {
        withTimeout(2_000) { released.await() }
      } finally {
        runner.close()
      }

      assertThat(fences).containsExactly(fence)
    }
  }

  @Test
  fun `a cancellation that is not the runner's own reconnects instead of ending it`() {
    runBlocking {
      val source = ReplayingSource(batch(1))
      val checkpointStore = RecordingCheckpointStore(loaded = CheckpointLong(0))
      var deliveries = 0
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Auto("cancelled-from-outside")

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              if (++deliveries == 1) throw CancellationException("Another scope closed")
            }
          }
      val runner =
          SubscriptionRunner(
              source,
              subscriber,
              checkpointStore,
              SingleInstanceSubscriptionOwnership,
              reconnectDelay = 10.milliseconds)

      runner.start()
      try {
        withTimeout(1_000) { checkpointStore.checkpointSaved.await() }
        assertThat(runner.isRunning).isTrue()
      } finally {
        runner.close()
      }

      assertThat(deliveries).isEqualTo(2)
      assertThat(checkpointStore.saved).containsExactly(CheckpointLong(1))
    }
  }

  @Test
  fun `automatic subscriber owns its ID before subscribing and releases on stop`() {
    runBlocking {
      val source = ControllableSource()
      val ownership = RecordingOwnership()
      val subscriber = automaticSubscriber("owned-subscriber")
      val runner =
          SubscriptionRunner(
              source,
              subscriber,
              RecordingCheckpointStore(),
              ownership = ownership,
              reconnectDelay = 10.milliseconds)

      runner.start()

      assertThat(withTimeout(1_000) { ownership.acquired.receive() }).isEqualTo("owned-subscriber")
      source.awaitSubscription()
      assertThat(runner.ownershipState.value).isEqualTo(SubscriptionOwnershipState.Owned)

      runner.stop()

      withTimeout(1_000) { ownership.released.await() }
      assertThat(runner.ownershipState.value).isEqualTo(SubscriptionOwnershipState.Waiting)
      runner.close()
    }
  }

  @Test
  fun `lost lease disconnects and reacquires before resubscribing`() {
    runBlocking {
      val source = ControllableSource()
      val ownership = FailFirstRenewalOwnership()
      val runner =
          SubscriptionRunner(
              source,
              automaticSubscriber("renewing-subscriber"),
              RecordingCheckpointStore(),
              ownership = ownership,
              reconnectDelay = 100.milliseconds)

      runner.start()
      val first = source.awaitSubscription()

      withTimeout(1_000) { runner.ownershipState.first { it is SubscriptionOwnershipState.Lost } }
      assertThat(first.batches.receiveCatching().isClosed).isTrue()
      assertThat(withTimeout(1_000) { ownership.acquired.receive() })
          .isEqualTo("renewing-subscriber")
      assertThat(withTimeout(1_000) { ownership.acquired.receive() })
          .isEqualTo("renewing-subscriber")
      source.awaitSubscription()
      runner.close()
    }
  }

  @Test
  fun `a source that left live and came back unseen still reports caught up`() {
    runBlocking {
      val status = MissedChangeStatus()
      val batches = Channel<SourceBatch<CounterEvent, CheckpointLong>>(Channel.UNLIMITED)
      val caughtUp = Channel<Unit>(Channel.UNLIMITED)
      val subscriber =
          object : EventSubscriber<CounterEvent, CheckpointLong> {
            override val checkpointing = CheckpointingPolicy.Manual<CheckpointLong>(null)

            override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {
              status.catchingUpForNextRead = true
            }

            override suspend fun onCaughtUp() {
              caughtUp.send(Unit)
            }
          }
      val runner =
          SubscriptionRunner(
              MissedChangeSource(batches, status),
              subscriber,
              RecordingCheckpointStore(),
              SingleInstanceSubscriptionOwnership,
              reconnectDelay = 10.milliseconds)
      runner.start()
      withTimeout(1_000) { caughtUp.receive() }
      // The start's own status signal would wake the runner and hide the missed change.
      delay(100.milliseconds)

      batches.send(batch(1))

      withTimeout(1_000) { caughtUp.receive() }
      runner.close()
    }
  }

  private fun runner(source: ControllableSource): SubscriptionRunner<CounterEvent, CheckpointLong> {
    val subscriber =
        object : EventSubscriber<CounterEvent, CheckpointLong> {
          override val checkpointing = CheckpointingPolicy.Manual<CheckpointLong>(null)

          override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {}
        }
    return SubscriptionRunner(
        source,
        subscriber,
        RecordingCheckpointStore(),
        SingleInstanceSubscriptionOwnership,
        reconnectDelay = 10.milliseconds)
  }

  private fun automaticSubscriber(id: String) =
      object : EventSubscriber<CounterEvent, CheckpointLong> {
        override val checkpointing = CheckpointingPolicy.Auto(id)

        override suspend fun onEvents(events: SubscriptionBatch<CounterEvent, CheckpointLong>) {}
      }

  private fun batch(checkpoint: Long): SourceBatch<CounterEvent, CheckpointLong> {
    val event = counterEventStartedFixture()
    return sourceBatchOf(
        SubscriptionEvent(
            checkpoint = CheckpointLong(checkpoint),
            committedEvent = event.committed("counter", 0)))
  }

  private class RecordingCheckpointStore(
      private val failFirstSave: Boolean = false,
      private val loaded: CheckpointLong? = null,
  ) : CheckpointStore<CheckpointLong> {
    val saved = mutableListOf<CheckpointLong>()
    val checkpointSaved = CompletableDeferred<Unit>()
    private var saveAttempts = 0

    override suspend fun save(id: String, checkpoint: CheckpointLong) {
      saveAttempts += 1
      if (failFirstSave && saveAttempts == 1) {
        throw IllegalStateException("checkpoint unavailable")
      }
      saved += checkpoint
      checkpointSaved.complete(Unit)
    }

    override suspend fun load(id: String): CheckpointLong? = loaded

    override suspend fun delete(id: String) {}
  }

  private class RecordingOwnership : SubscriptionOwnership {
    val acquired = Channel<String>(Channel.UNLIMITED)
    val released = CompletableDeferred<Unit>()

    override suspend fun acquire(subscriptionId: String): SubscriptionLease {
      acquired.send(subscriptionId)
      return object : SubscriptionLease {
        override val renewalInterval = null

        override suspend fun renew() = Unit

        override suspend fun release() {
          released.complete(Unit)
        }
      }
    }
  }

  private class FailFirstRenewalOwnership : SubscriptionOwnership {
    val acquired = Channel<String>(Channel.UNLIMITED)
    private var acquisitionCount = 0

    override suspend fun acquire(subscriptionId: String): SubscriptionLease {
      acquired.send(subscriptionId)
      acquisitionCount++
      val failsRenewal = acquisitionCount == 1
      return object : SubscriptionLease {
        override val renewalInterval = 10.milliseconds

        override suspend fun renew() {
          if (failsRenewal) error("lease lost")
        }

        override suspend fun release() = Unit
      }
    }
  }

  private open class ControllableSource : EventSubscriptionSource<CounterEvent, CheckpointLong> {
    private val subscriptions = Channel<ControlledSubscription>(Channel.UNLIMITED)
    private var closed = false

    override val isClosed: Boolean
      get() = closed

    override fun subscribeToEvents(
        start: SubscriptionStart<CheckpointLong>,
        filter: EventFilter,
        options: SubscriptionOptions?,
    ): EventSubscription<CounterEvent, CheckpointLong> {
      check(!closed)
      val subscription = ControlledSubscription(Channel(Channel.UNLIMITED))
      subscriptions.trySend(subscription).getOrThrow()
      return EventSubscription(subscription.batches, subscription.status)
    }

    suspend fun awaitSubscription(): ControlledSubscription =
        withTimeout(1_000) { subscriptions.receive() }

    override suspend fun close() {
      closed = true
      subscriptions.close()
    }
  }

  private class ReplayingSource(
      private val replayBatch: SourceBatch<CounterEvent, CheckpointLong>,
  ) : EventSubscriptionSource<CounterEvent, CheckpointLong> {
    val starts = mutableListOf<SubscriptionStart<CheckpointLong>>()
    private var closed = false

    override val isClosed: Boolean
      get() = closed

    override fun subscribeToEvents(
        start: SubscriptionStart<CheckpointLong>,
        filter: EventFilter,
        options: SubscriptionOptions?,
    ): EventSubscription<CounterEvent, CheckpointLong> {
      starts += start
      val batches = Channel<SourceBatch<CounterEvent, CheckpointLong>>(1)
      batches.trySend(replayBatch).getOrThrow()
      return EventSubscription(batches, MutableStateFlow(EventSubscriptionStatus.CatchingUp))
    }

    override suspend fun close() {
      closed = true
    }
  }

  /** Its collectors only ever see Live, as if a brief change came and went between their reads. */
  @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
  private class MissedChangeStatus(
      private val seen: MutableStateFlow<EventSubscriptionStatus> =
          MutableStateFlow(EventSubscriptionStatus.Live),
  ) : StateFlow<EventSubscriptionStatus> by seen {
    @Volatile var catchingUpForNextRead = false

    override val value: EventSubscriptionStatus
      get() {
        if (!catchingUpForNextRead) return seen.value
        catchingUpForNextRead = false
        return EventSubscriptionStatus.CatchingUp
      }
  }

  private class MissedChangeSource(
      private val batches: Channel<SourceBatch<CounterEvent, CheckpointLong>>,
      private val status: StateFlow<EventSubscriptionStatus>,
  ) : EventSubscriptionSource<CounterEvent, CheckpointLong> {
    override val isClosed = false

    override fun subscribeToEvents(
        start: SubscriptionStart<CheckpointLong>,
        filter: EventFilter,
        options: SubscriptionOptions?,
    ): EventSubscription<CounterEvent, CheckpointLong> = EventSubscription(batches, status)

    override suspend fun close() {}
  }

  private data class ControlledSubscription(
      val batches: Channel<SourceBatch<CounterEvent, CheckpointLong>>,
      val status: MutableStateFlow<EventSubscriptionStatus> =
          MutableStateFlow(EventSubscriptionStatus.Initialising),
  )
}

private fun sourceBatchOf(
    vararg events: SubscriptionEvent<CounterEvent, CheckpointLong>
): SourceBatch<CounterEvent, CheckpointLong> = SourceBatch(events.toList())
