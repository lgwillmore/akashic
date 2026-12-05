package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.stubs.CounterEvent
import codes.laurence.akashic.core.stubs.CounterEventDataP
import codes.laurence.akashic.core.stubs.CounterEventSerializer
import codes.laurence.akashic.core.stubs.CounterTypeNames
import codes.laurence.akashic.core.stubs.randString
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

typealias CounterEventStorePostgres = AggregateEventStorePostgres<CounterEvent, CounterEventDataP>

fun counterEventStorePostgres(
    database: R2dbcDatabase,
    typeName: String = randString(),
    tableConfig: EventTableConfig = EventTableConfig(),
): CounterEventStorePostgres {
  return AggregateEventStorePostgres(
      aggregateTypes =
          CounterTypeNames.copy(
              aggregate = typeName,
          ),
      database = database,
      codec = CounterEventSerializer,
      tableConfig = tableConfig)
}
