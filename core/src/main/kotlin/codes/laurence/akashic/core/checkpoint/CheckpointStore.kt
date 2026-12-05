package codes.laurence.akashic.core.checkpoint

import codes.laurence.akashic.core.event.subscription.LeaseFence
import codes.laurence.akashic.core.event.subscription.SubscriptionOwnershipLostException

/** Durable resume-position store keyed by stable subscriber identity. */
interface CheckpointStore<CHECKPOINT : Checkpoint> {
  suspend fun save(id: String, checkpoint: CHECKPOINT)

  /**
   * Saves for the holder of a lease. A store that can tell from [fence] that the lease is no longer
   * held throws [SubscriptionOwnershipLostException] and saves nothing; one that cannot saves as
   * [save] does.
   */
  suspend fun save(id: String, checkpoint: CHECKPOINT, fence: LeaseFence?) = save(id, checkpoint)

  suspend fun load(id: String): CHECKPOINT?

  suspend fun delete(id: String)
}
