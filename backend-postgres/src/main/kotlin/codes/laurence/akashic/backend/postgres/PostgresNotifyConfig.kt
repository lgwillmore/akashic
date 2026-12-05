package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Wake-up, retry, and stream options for PostgreSQL subscriptions driven by `LISTEN`/`NOTIFY`.
 *
 * A subscription reads the events table when its [PostgresNotifyListener] reports a notification,
 * and otherwise every [fallbackPollInterval], which bounds the delay should a notification be lost
 * while the listener reconnects.
 */
data class PostgresNotifyConfig(
    val fallbackPollInterval: Duration = 1.seconds,
    val errorRetryInterval: Duration = 5.seconds,
    val options: SubscriptionOptions = SubscriptionOptions(),
) {
  init {
    require(fallbackPollInterval.isPositive()) { "fallbackPollInterval must be positive" }
    require(errorRetryInterval.isPositive()) { "errorRetryInterval must be positive" }
  }
}
