package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.aggregate.AggregateDefinition
import codes.laurence.akashic.core.backends.EventStoreProvider
import codes.laurence.akashic.core.event.store.AggregateEventStore
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

class EventStoreProviderPostgres(
    private val database: R2dbcDatabase,
    private val tableConfig: EventTableConfig = EventTableConfig(),
) : EventStoreProvider {
  override fun <EVENT : Any, EVENT_PERSISTED : Any> aggregateStore(
      definition: AggregateDefinition<*, *, EVENT, EVENT_PERSISTED>
  ): AggregateEventStore<EVENT> {
    return AggregateEventStorePostgres(
        aggregateTypes = definition.eventTypes,
        database = database,
        codec = definition.eventCodec,
        tableConfig = tableConfig,
    )
  }
}
