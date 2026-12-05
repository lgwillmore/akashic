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

/** Delivers one aggregate type's events by polling the events table. */
class AggregateEventSubscriptionSourcePostgresPolling<EVENT : Any, EVENT_PERSISTED : Any>(
    aggregateTypes: EventTypeNames.ForAggregate<EVENT>,
    database: R2dbcDatabase,
    codec: Codec<EVENT, EVENT_PERSISTED>,
    private val subscriptionConfig: PostgresPollingConfig = PostgresPollingConfig(),
    tableConfig: EventTableConfig = EventTableConfig()
) : AggregateEventSubscriptionSource<EVENT, CheckpointLong> {

  private val lifecycle =
      SubscriptionSourceLifecycle(
          Dispatchers.Default,
          "AggregateEventSubscriptionSourcePostgresPolling-${aggregateTypes.aggregate}")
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
                  "AggregateEventSubscriptionSourcePostgresPolling.${aggregateTypes.aggregate}"),
          errorRetryInterval = subscriptionConfig.errorRetryInterval,
      )
  private val idle = PollingIdle(subscriptionConfig.pollInterval)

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
