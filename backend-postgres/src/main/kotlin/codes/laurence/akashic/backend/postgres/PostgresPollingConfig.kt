package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Polling and stream options for PostgreSQL subscriptions that poll the events table. */
data class PostgresPollingConfig(
    val pollInterval: Duration = 20.milliseconds,
    val options: SubscriptionOptions = SubscriptionOptions(),
) {
  init {
    require(pollInterval.isPositive()) { "pollInterval must be positive" }
  }
}
