package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.event.EventTypeNames
import codes.laurence.akashic.core.event.subscription.EventFilter
import codes.laurence.akashic.core.event.subscription.EventSubscription
import codes.laurence.akashic.core.event.subscription.GlobalEventSubscriptionSource
import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import codes.laurence.akashic.core.event.subscription.SubscriptionSourceLifecycle
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

/**
 * Delivers every aggregate's events, reading the events table when [listener] reports any append
 * and otherwise every [PostgresNotifyConfig.fallbackPollInterval].
 */
class GlobalEventSubscriptionSourcePostgresNotify<EVENT : Any, EVENT_PERSISTED : Any>(
    database: R2dbcDatabase,
    codec: Codec<EVENT, EVENT_PERSISTED>,
    @Suppress("unused") private val globalTypes: EventTypeNames.Global<EVENT>,
    listener: PostgresNotifyListener,
    private val subscriptionConfig: PostgresNotifyConfig = PostgresNotifyConfig(),
    tableConfig: EventTableConfig = EventTableConfig()
) : GlobalEventSubscriptionSource<EVENT, CheckpointLong> {

  init {
    requireSameChannel(listener, tableConfig)
  }

  private val lifecycle =
      SubscriptionSourceLifecycle(
          Dispatchers.Default, "GlobalEventSubscriptionSourcePostgresNotify")
  private val loop =
      PostgresSubscriptionLoop(
          database = database,
          eventsTable = Events(tableConfig),
          codec = codec,
          scope = null,
          lifecycle = lifecycle,
          logger = KotlinLogging.logger("GlobalEventSubscriptionSourcePostgresNotify"),
          errorRetryInterval = subscriptionConfig.errorRetryInterval,
      )
  private val idle = NotifyIdle(listener.wakes(), subscriptionConfig.fallbackPollInterval)

  override val isClosed: Boolean
    get() = lifecycle.isClosed

  override fun subscribeToEvents(
      start: SubscriptionStart<CheckpointLong>,
      filter: EventFilter,
      options: SubscriptionOptions?,
  ): EventSubscription<EVENT, CheckpointLong> =
      loop.subscribe(start, filter, options ?: subscriptionConfig.options, idle)

  override suspend fun close() {
    lifecycle.close()
  }
}
