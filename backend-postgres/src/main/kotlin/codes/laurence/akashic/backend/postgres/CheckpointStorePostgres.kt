package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.checkpoint.Checkpoint
import codes.laurence.akashic.core.checkpoint.CheckpointSerializer
import codes.laurence.akashic.core.checkpoint.CheckpointStore
import codes.laurence.akashic.core.event.subscription.LeaseFence
import kotlinx.coroutines.flow.firstOrNull
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.upsert

class CheckpointStorePostgres<CHECKPOINT : Checkpoint>(
    private val database: R2dbcDatabase,
    private val serializer: CheckpointSerializer<CHECKPOINT>,
    tableConfig: CheckpointTableConfig = CheckpointTableConfig()
) : CheckpointStore<CHECKPOINT> {

  private val checkpointsTable = SubscriptionCheckpoints(tableConfig)

  /**
   * One upsert, since every subscriber saves after each batch: a delete and an insert took a round
   * trip more and left a dead row and two index changes behind each save.
   */
  override suspend fun save(id: String, checkpoint: CHECKPOINT) = save(id, checkpoint, null)

  /**
   * With a lease of this backend's, the lease's row is read and held in the save's own transaction.
   * A runner that has taken the subscription since waits for the save, or was first and is found
   * here; either way a save from the runner that lost it is refused. The row is not asked whether
   * it has expired: an expired lease nobody else has taken is still this runner's to save under.
   */
  override suspend fun save(id: String, checkpoint: CHECKPOINT, fence: LeaseFence?) {
    // Serialize before the transaction: the serializer may suspend on I/O.
    val data = serializer.serialize(checkpoint)
    val lease = fence as? PostgresLeaseFence
    suspendTransaction(database) {
      if (lease != null) {
        val leases = SubscriptionLeases(lease.tableName)
        val owner =
            leases
                .selectAll()
                .where { leases.subscriptionId eq lease.subscriptionId }
                .forUpdate()
                .firstOrNull()
                ?.get(leases.ownerId)
        if (owner != lease.ownerId) throw SubscriptionOwnershipLost(lease.subscriptionId)
      }
      checkpointsTable.upsert {
        it[checkpointsTable.subscriptionId] = id
        it[checkpointsTable.checkpointType] = serializer.checkpointType
        it[checkpointsTable.checkpointData] = data
      }
    }
  }

  override suspend fun load(id: String): CHECKPOINT? {
    val data =
        suspendTransaction(database) {
          checkpointsTable
              .selectAll()
              .where {
                (checkpointsTable.subscriptionId eq id) and
                    (checkpointsTable.checkpointType eq serializer.checkpointType)
              }
              .firstOrNull()
              ?.get(checkpointsTable.checkpointData)
        }
    // Deserialize outside the transaction: the serializer may suspend on I/O.
    return data?.let { serializer.deserialize(it) }
  }

  override suspend fun delete(id: String) {
    suspendTransaction(database) {
      checkpointsTable.deleteWhere {
        (checkpointsTable.subscriptionId eq id) and
            (checkpointsTable.checkpointType eq serializer.checkpointType)
      }
    }
  }
}

data class CheckpointTableConfig(
    val tableName: String = "event_sourcing.subscription_checkpoints",
    val subscriptionIdColumnName: String = "subscription_id",
    val checkpointTypeColumnName: String = "checkpoint_type",
    val checkpointDataColumnName: String = "checkpoint_data"
)

class SubscriptionCheckpoints(config: CheckpointTableConfig) : Table(name = config.tableName) {
  val subscriptionId = varchar(config.subscriptionIdColumnName, 200)
  val checkpointType = varchar(config.checkpointTypeColumnName, 200)
  val checkpointData = binary(config.checkpointDataColumnName)

  override val primaryKey = PrimaryKey(subscriptionId, checkpointType)
}
