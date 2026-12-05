package codes.laurence.akashic.core.event.subscription

import codes.laurence.akashic.core.checkpoint.Checkpoint
import codes.laurence.akashic.core.checkpoint.CheckpointStore
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs an [EventSubscriber], managing reconnection, lifecycle, and optional checkpoint persistence.
 */
class SubscriptionRunner<EVENT, CHECKPOINT : Checkpoint>(
    private val source: EventSubscriptionSource<EVENT, CHECKPOINT>,
    private val subscriber: EventSubscriber<EVENT, CHECKPOINT>,
    private val checkpointStore: CheckpointStore<CHECKPOINT>,
    private val ownership: SubscriptionOwnership,
    private val initialDelay: Duration = Duration.ZERO,
    private val reconnectDelay: Duration = 5.seconds,
) {

  private val logger = KotlinLogging.logger("SubscriptionRunner.${subscriber::class.simpleName}")
  private val mutex = Mutex()
  private val mutableState =
      MutableStateFlow<SubscriptionRunnerState>(SubscriptionRunnerState.Stopped)
  private val mutableOwnershipState =
      MutableStateFlow<SubscriptionOwnershipState>(
          when (subscriber.checkpointing) {
            is CheckpointingPolicy.Auto -> SubscriptionOwnershipState.Waiting
            is CheckpointingPolicy.Manual -> SubscriptionOwnershipState.NotRequired
          })
  private var context: SubscriptionContext? = null

  /**
   * The checkpoint of the last batch the subscriber handled, kept across connections and across
   * [stop] and [start]. A manual subscriber is resubscribed after it: its policy holds only where
   * it began, and going back there would deliver again everything it has handled since.
   */
  @Volatile private var handled: CHECKPOINT? = null

  val state: StateFlow<SubscriptionRunnerState> = mutableState.asStateFlow()
  val ownershipState: StateFlow<SubscriptionOwnershipState> = mutableOwnershipState.asStateFlow()

  val isRunning: Boolean
    get() = state.value == SubscriptionRunnerState.Running

  val isClosed: Boolean
    get() = state.value == SubscriptionRunnerState.Closed

  suspend fun start() {
    mutex.withLock {
      check(!isClosed) { "Runner is closed" }
      context?.let { existing ->
        if (!existing.processorJob.isCompleted) {
          throw IllegalStateException("Already running")
        }
        existing.runJob.cancel()
        context = null
      }

      val initialCheckpoint = initialCheckpoint()
      val runJob = SupervisorJob()
      val scope =
          CoroutineScope(
              runJob +
                  Dispatchers.IO +
                  CoroutineName("SubscriptionRunner-${subscriber::class.simpleName}"))
      val processorJob =
          scope.launch(start = CoroutineStart.LAZY) {
            try {
              runProcessor(initialCheckpoint)
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              // An Error is not retried, and it ends this runner: said here, or nothing says it.
              logger.error(e) {
                "Processor for ${subscriber::class.simpleName} ended on an error and will not reconnect"
              }
              throw e
            } finally {
              // In one step: a close between a check and a write here would be undone by the write.
              mutableState.update {
                if (it == SubscriptionRunnerState.Closed) it else SubscriptionRunnerState.Stopped
              }
            }
          }

      context = SubscriptionContext(runJob, processorJob)
      mutableState.value = SubscriptionRunnerState.Running
      processorJob.start()
    }
  }

  suspend fun stop() {
    val contextToStop =
        mutex.withLock {
          if (isClosed) return
          context
              ?: run {
                mutableState.value = SubscriptionRunnerState.Stopped
                return
              }
        }

    logger.info { "Stopping runner for ${subscriber::class.simpleName}" }
    contextToStop.runJob.cancelAndJoin()
    mutex.withLock {
      if (context === contextToStop) {
        context = null
        mutableState.value = SubscriptionRunnerState.Stopped
      }
    }
  }

  suspend fun close() {
    val contextToClose =
        mutex.withLock {
          if (isClosed) return
          mutableState.value = SubscriptionRunnerState.Closed
          context.also { context = null }
        }

    contextToClose?.runJob?.cancelAndJoin()
  }

  private suspend fun runProcessor(initialCheckpoint: CHECKPOINT?) {
    var checkpoint = initialCheckpoint
    logger.info {
      "Processor for ${subscriber::class.simpleName} starting with initial delay $initialDelay"
    }
    delay(initialDelay)

    while (currentCoroutineContext().isActive) {
      try {
        // A connection that failed returned nothing, and has still handled what it handled.
        handled?.let { checkpoint = it }
        checkpoint = runConnection(checkpoint)
        logger.debug {
          "Event stream for ${subscriber::class.simpleName} ended; reconnecting if still active"
        }
      } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        logger.error(e) {
          "Processor for ${subscriber::class.simpleName} was cancelled from outside the runner; reconnecting from checkpoint $checkpoint"
        }
      } catch (e: SubscriptionOwnershipUnavailableException) {
        logger.debug { "Subscription ownership unavailable: ${e.message}" }
      } catch (e: SubscriptionOwnershipLostException) {
        logger.warn(e) { "Subscription ownership was lost; reconnecting" }
      } catch (e: Exception) {
        logger.error(e) {
          "Processor for ${subscriber::class.simpleName} failed; reconnecting from checkpoint $checkpoint"
        }
      }

      if (currentCoroutineContext().isActive) {
        delay(reconnectDelay)
      }
    }
  }

  private suspend fun runConnection(initialCheckpoint: CHECKPOINT?): CHECKPOINT? {
    val lease = acquireLease()
    return try {
      coroutineScope {
        val ownedJob = Job(currentCoroutineContext()[Job])
        val ownedScope = CoroutineScope(currentCoroutineContext() + ownedJob)
        val renewalJob = lease?.renewalInterval?.let { launchRenewal(lease, it) }
        var started = false
        try {
          val checkpoint = loadConnectionCheckpoint(initialCheckpoint)
          started = true
          subscriber.onStarted(checkpoint, ownedScope)
          runDelivery(checkpoint, lease?.fence)
        } finally {
          withContext(NonCancellable) {
            ownedJob.cancelAndJoin()
            renewalJob?.cancelAndJoin()
            if (started) subscriber.onStopped()
          }
        }
      }
    } finally {
      releaseLease(lease)
    }
  }

  private suspend fun runDelivery(
      initialCheckpoint: CHECKPOINT?,
      fence: LeaseFence?,
  ): CHECKPOINT? = coroutineScope {
    var checkpoint = initialCheckpoint
    val start =
        checkpoint?.let { SubscriptionStart.AfterCheckpoint(it) } ?: SubscriptionStart.FromBeginning
    val subscription = source.subscribeToEvents(start)
    val signals = Channel<Unit>(Channel.CONFLATED)
    val readiness = Mutex()
    var caughtUp = false

    suspend fun fallBehind() {
      readiness.withLock {
        if (caughtUp) {
          caughtUp = false
          subscriber.onFellBehind()
        }
      }
    }

    // Events put the subscriber behind until they are handled. A position with no events does not:
    // there was nothing in it for this subscriber.
    suspend fun process(batch: SourceBatch<EVENT, CHECKPOINT>, preceding: CHECKPOINT?): CHECKPOINT {
      if (batch.events.isNotEmpty()) fallBehind()
      return processBatch(batch, preceding, fence)
    }

    // The source's status is a state, and a collector of it sees the latest value, not every one.
    // Readiness therefore follows what the status is when it is looked at, never a value collected
    // earlier: a collector held up after reading one would otherwise act on a status long gone.
    suspend fun fallBehindIfSourceLeftLive() {
      readiness.withLock {
        if (caughtUp && subscription.status.value != EventSubscriptionStatus.Live) {
          caughtUp = false
          subscriber.onFellBehind()
        }
      }
    }

    val statusJob = launch {
      subscription.status.collect { status ->
        // This collector only fails the session on a disconnect and wakes the loop below, which
        // owns readiness. It never waits for readiness itself: a subscriber's callback still
        // running holds it, and a collector waiting there would not see the source disconnect, so
        // nothing would interrupt the callback.
        if (status == EventSubscriptionStatus.Disconnected) error("Event source disconnected")
        signals.trySend(Unit)
      }
    }
    try {
      while (true) {
        fallBehindIfSourceLeftLive()
        val queued =
            readiness.withLock {
              val sourceLive = subscription.status.value == EventSubscriptionStatus.Live
              val queued = subscription.batches.tryReceive()
              queued.exceptionOrNull()?.let { throw it }
              if (queued.isFailure && !queued.isClosed && !caughtUp && sourceLive) {
                caughtUp = true
                subscriber.onCaughtUp()
              }
              queued
            }
        if (queued.isClosed) break
        val batch = queued.getOrNull()
        if (batch != null) {
          checkpoint = process(batch, checkpoint)
          continue
        }
        // The status collector sees a change only when the value differs from the last it saw, so
        // it misses a source that left a status and came back to it: Live while the runner was
        // behind, or not Live while it was caught up. The runner therefore watches for the status
        // that would change its readiness itself: first reads the current value and cannot miss
        // it.
        val wasCaughtUp = readiness.withLock { caughtUp }
        val statusTurned =
            async(start = CoroutineStart.UNDISPATCHED) {
              subscription.status.first { (it == EventSubscriptionStatus.Live) != wasCaughtUp }
            }
        val received =
            try {
              select<Received<EVENT, CHECKPOINT>> {
                subscription.batches.onReceiveCatching {
                  it.exceptionOrNull()?.let { cause -> throw cause }
                  Received(it.getOrNull(), ended = it.isClosed)
                }
                signals.onReceive { Received(null) }
                statusTurned.onAwait { Received(null) }
              }
            } finally {
              statusTurned.cancel()
            }
        if (received.ended) break
        received.batch?.let { checkpoint = process(it, checkpoint) }
      }
      checkpoint
    } finally {
      subscription.batches.cancel()
      withContext(NonCancellable) {
        try {
          statusJob.cancelAndJoin()
          fallBehind()
        } finally {
          subscription.cancelAndJoin()
          signals.close()
        }
      }
    }
  }

  private suspend fun acquireLease(): SubscriptionLease? {
    val policy = subscriber.checkpointing
    if (policy !is CheckpointingPolicy.Auto) {
      mutableOwnershipState.value = SubscriptionOwnershipState.NotRequired
      return null
    }

    mutableOwnershipState.value = SubscriptionOwnershipState.Acquiring
    return try {
      ownership.acquire(policy.subscriberId).also {
        mutableOwnershipState.value = SubscriptionOwnershipState.Owned
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      mutableOwnershipState.value = SubscriptionOwnershipState.Unavailable(e)
      throw e
    }
  }

  private fun CoroutineScope.launchRenewal(lease: SubscriptionLease, interval: Duration): Job {
    require(interval.isPositive()) { "Subscription lease renewal interval must be positive" }
    return launch {
      while (currentCoroutineContext().isActive) {
        delay(interval)
        try {
          // A renewal that does not answer within the interval is taken for a lease that is lost.
          // Waiting on it would leave this runner working, unrenewed, past the lease's end, while
          // another runner took the subscription.
          withTimeoutOrNull(interval) { lease.renew() }
              ?: throw SubscriptionOwnershipLostException(
                  "Subscription lease renewal did not answer within $interval")
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          mutableOwnershipState.value = SubscriptionOwnershipState.Lost(e)
          throw e
        }
      }
    }
  }

  private suspend fun releaseLease(lease: SubscriptionLease?) {
    if (lease == null) return
    withContext(NonCancellable) {
      try {
        lease.release()
        if (mutableOwnershipState.value == SubscriptionOwnershipState.Owned) {
          mutableOwnershipState.value = SubscriptionOwnershipState.Waiting
        }
      } catch (e: Exception) {
        mutableOwnershipState.value = SubscriptionOwnershipState.Lost(e)
        logger.error(e) { "Failed to release subscription ownership" }
      }
    }
  }

  /**
   * Hands the batch's events to the subscriber and moves the checkpoint to where the batch brings
   * it, which is past its last event when the source read further and found nothing more.
   */
  private suspend fun processBatch(
      batch: SourceBatch<EVENT, CHECKPOINT>,
      precedingCheckpoint: CHECKPOINT?,
      fence: LeaseFence?,
  ): CHECKPOINT {
    currentCoroutineContext().ensureActive()
    if (batch.events.isNotEmpty()) {
      subscriber.onEvents(SubscriptionBatch(batch.events, precedingCheckpoint))
    }
    val nextCheckpoint = batch.checkpoint
    when (val checkpointingPolicy = subscriber.checkpointing) {
      is CheckpointingPolicy.Auto ->
          checkpointStore.save(checkpointingPolicy.subscriberId, nextCheckpoint, fence)
      is CheckpointingPolicy.Manual<CHECKPOINT> ->
          batch.readThrough?.let { subscriber.onReadThrough(it) }
    }
    handled = nextCheckpoint
    return nextCheckpoint
  }

  private fun initialCheckpoint(): CHECKPOINT? =
      when (val checkpointingPolicy = subscriber.checkpointing) {
        is CheckpointingPolicy.Auto -> null
        is CheckpointingPolicy.Manual<CHECKPOINT> ->
            handled ?: checkpointingPolicy.initialCheckpoint
      }

  private suspend fun loadConnectionCheckpoint(currentCheckpoint: CHECKPOINT?): CHECKPOINT? =
      when (val checkpointingPolicy = subscriber.checkpointing) {
        is CheckpointingPolicy.Auto -> checkpointStore.load(checkpointingPolicy.subscriberId)
        is CheckpointingPolicy.Manual<CHECKPOINT> -> currentCheckpoint
      }

  /** What a wait for the source gave: a batch, a wake-up with none, or the end of delivery. */
  private class Received<EVENT, CHECKPOINT : Checkpoint>(
      val batch: SourceBatch<EVENT, CHECKPOINT>?,
      val ended: Boolean = false,
  )

  private data class SubscriptionContext(
      val runJob: Job,
      val processorJob: Job,
  )
}

/** Lifecycle of a [SubscriptionRunner]. */
sealed interface SubscriptionRunnerState {
  data object Stopped : SubscriptionRunnerState

  data object Running : SubscriptionRunnerState

  data object Closed : SubscriptionRunnerState
}
