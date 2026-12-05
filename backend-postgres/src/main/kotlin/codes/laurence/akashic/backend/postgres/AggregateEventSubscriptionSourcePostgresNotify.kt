package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.event.EventTypeNames
import codes.laurence.akashic.core.event.subscription.AggregateEventSubscriptionSource
import codes.laurence.akashic.core.event.subscription.EventFilter
import codes.laurence.akashic.core.event.subscription.EventSubscription
import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import codes.laurence.akashic.core.event.subscription.SubscriptionSourceLifecycle
import codes.laurence.akashic.core.event.subscription.SubscriptionStart
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

/**
 * Delivers one aggregate type's events, reading the events table when [listener] reports an append
 * to that aggregate type and otherwise every [PostgresNotifyConfig.fallbackPollInterval].
 */
class AggregateEventSubscriptionSourcePostgresNotify<EVENT : Any, EVENT_PERSISTED : Any>(
    aggregateTypes: EventTypeNames.ForAggregate<EVENT>,
    database: R2dbcDatabase,
    codec: Codec<EVENT, EVENT_PERSISTED>,
    listener: PostgresNotifyListener,
    private val subscriptionConfig: PostgresNotifyConfig = PostgresNotifyConfig(),
    tableConfig: EventTableConfig = EventTableConfig()
) : AggregateEventSubscriptionSource<EVENT, CheckpointLong> {

  init {
    requireSameChannel(listener, tableConfig)
  }

  private val lifecycle =
      SubscriptionSourceLifecycle(
          Dispatchers.Default,
          "AggregateEventSubscriptionSourcePostgresNotify-${aggregateTypes.aggregate}")
  private val eventsTable = Events(tableConfig)
  private val loop =
      PostgresSubscriptionLoop(
          database = database,
          eventsTable = eventsTable,
          codec = codec,
          scope = eventsTable.aggregateType eq aggregateTypes.aggregate,
          lifecycle = lifecycle,
          logger =
              KotlinLogging.logger(
                  "AggregateEventSubscriptionSourcePostgresNotify.${aggregateTypes.aggregate}"),
          errorRetryInterval = subscriptionConfig.errorRetryInterval,
      )
  private val idle =
      NotifyIdle(listener.wakes(aggregateTypes.aggregate), subscriptionConfig.fallbackPollInterval)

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

internal fun requireSameChannel(listener: PostgresNotifyListener, tableConfig: EventTableConfig) {
  require(listener.channel == tableConfig.notifyChannel) {
    "Listener on channel ${listener.channel} cannot serve table ${tableConfig.tableName}, " +
        "which notifies on ${tableConfig.notifyChannel}"
  }
}
