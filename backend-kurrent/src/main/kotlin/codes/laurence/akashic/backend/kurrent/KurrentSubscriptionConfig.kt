package codes.laurence.akashic.backend.kurrent

import codes.laurence.akashic.core.event.subscription.SubscriptionOptions

/** Stream options for Kurrent event subscriptions. */
data class KurrentSubscriptionConfig(
    val options: SubscriptionOptions = SubscriptionOptions(),
    /**
     * How often the server says how far it has read while it passes over streams that are not the
     * subscription's, counted in windows of [KURRENT_FILTER_WINDOW] events. Each report becomes a
     * checkpoint, so a smaller number saves more often and a larger one leaves more to read again
     * after a restart.
     */
    val readThroughInterval: Int = 32,
) {
  init {
    require(readThroughInterval > 0) { "readThroughInterval must be positive" }
  }
}

/** The server's unit for reporting its position on a filtered subscription. */
const val KURRENT_FILTER_WINDOW = 32
