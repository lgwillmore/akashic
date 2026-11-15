package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.backends.CheckpointStoreProvider
import codes.laurence.akashic.core.checkpoint.Checkpoint
import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.checkpoint.CheckpointLongSerializer
import codes.laurence.akashic.core.checkpoint.CheckpointSerializer
import codes.laurence.akashic.core.checkpoint.CheckpointStore
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

class CheckpointStoreProviderPostgres<CHECKPOINT : Checkpoint>(
    private val database: R2dbcDatabase,
    private val serializer: CheckpointSerializer<CHECKPOINT>,
    private val tableConfig: CheckpointTableConfig = CheckpointTableConfig(),
) : CheckpointStoreProvider<CHECKPOINT> {

  override fun checkpointStore(): CheckpointStore<CHECKPOINT> {
    return CheckpointStorePostgres(
        database = database,
        serializer = serializer,
        tableConfig = tableConfig,
    )
  }

  companion object {
    fun ofLong(
        database: R2dbcDatabase,
        tableConfig: CheckpointTableConfig = CheckpointTableConfig(),
    ): CheckpointStoreProviderPostgres<CheckpointLong> =
        CheckpointStoreProviderPostgres(
            database = database,
            serializer = CheckpointLongSerializer(),
            tableConfig = tableConfig,
        )
  }
}
