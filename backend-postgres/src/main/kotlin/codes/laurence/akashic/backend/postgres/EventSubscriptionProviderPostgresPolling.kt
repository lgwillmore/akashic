package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.aggregate.AggregateDefinition
import codes.laurence.akashic.core.backends.EventSubscriptionProvider
import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.codec.Codec
import codes.laurence.akashic.core.event.EventTypeNames
import codes.laurence.akashic.core.event.subscription.AggregateEventSubscriptionSource
import codes.laurence.akashic.core.event.subscription.GlobalEventSubscriptionSource
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

/** Subscription sources that poll the events table. The default for [BackendProviderPostgres]. */
class EventSubscriptionProviderPostgresPolling(
    private val database: R2dbcDatabase,
    private val subscriptionConfig: PostgresPollingConfig = PostgresPollingConfig(),
    private val tableConfig: EventTableConfig = EventTableConfig(),
) : EventSubscriptionProvider<CheckpointLong> {

  override fun <EVENT : Any, EVENT_PERSISTED : Any> aggregateSubscriptionSource(
      definition: AggregateDefinition<*, *, EVENT, EVENT_PERSISTED>,
  ): AggregateEventSubscriptionSource<EVENT, CheckpointLong> =
      AggregateEventSubscriptionSourcePostgresPolling(
          aggregateTypes = definition.eventTypes,
          database = database,
          codec = definition.eventCodec,
          subscriptionConfig = subscriptionConfig,
          tableConfig = tableConfig,
      )

  override fun <EVENT : Any, EVENT_PERSISTED : Any> globalSubscriptionSource(
      globalTypes: EventTypeNames.Global<EVENT>,
      codec: Codec<EVENT, EVENT_PERSISTED>,
  ): GlobalEventSubscriptionSource<EVENT, CheckpointLong> =
      GlobalEventSubscriptionSourcePostgresPolling(
          database = database,
          codec = codec,
          globalTypes = globalTypes,
          subscriptionConfig = subscriptionConfig,
          tableConfig = tableConfig,
      )
}
