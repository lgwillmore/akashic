package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.core.backends.SubscriptionOwnershipProvider
import codes.laurence.akashic.core.event.subscription.LeaseFence
import codes.laurence.akashic.core.event.subscription.SubscriptionLease
import codes.laurence.akashic.core.event.subscription.SubscriptionOwnership
import codes.laurence.akashic.core.event.subscription.SubscriptionOwnershipLostException
import codes.laurence.akashic.core.event.subscription.SubscriptionOwnershipUnavailableException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.firstOrNull
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.datetime.timestamp
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** PostgreSQL leases providing one active runner per stable automatic subscriber ID. */
class SubscriptionOwnershipPostgres(
    private val database: R2dbcDatabase,
    private val instanceId: String = Uuid.random().toString(),
    private val leaseDuration: Duration = 30.seconds,
    private val renewalInterval: Duration = leaseDuration / 3,
    tableName: String = "event_sourcing.subscription_leases",
) : SubscriptionOwnership, SubscriptionOwnershipProvider {
  init {
    require(instanceId.isNotBlank()) { "instanceId must not be blank" }
    require(instanceId.length <= 63) { "instanceId must not exceed 63 characters" }
    require(leaseDuration.isPositive()) { "leaseDuration must be positive" }
    require(renewalInterval.isPositive()) { "renewalInterval must be positive" }
    require(renewalInterval < leaseDuration) {
      "renewalInterval must be shorter than leaseDuration"
    }
  }

  private val leases = SubscriptionLeases(tableName)
  private val tableName = tableName
  private val leaseSeconds = leaseDuration.inWholeMilliseconds / 1000.0

  override fun subscriptionOwnership(): SubscriptionOwnership = this

  override suspend fun acquire(subscriptionId: String): SubscriptionLease {
    require(subscriptionId.isNotBlank()) { "subscriptionId must not be blank" }
    require(subscriptionId.length <= 200) { "subscriptionId must not exceed 200 characters" }
    val leaseOwnerId = "$instanceId:${Uuid.random()}"
    claim(subscriptionId, leaseOwnerId)
    return PostgresSubscriptionLease(subscriptionId, leaseOwnerId)
  }

  // Expiry is judged by the database's clock alone, in the statement that takes or renews the
  // lease. Compared with each instance's own clock, an instance running ahead would take a lease
  // that was still good.
  private suspend fun claim(subscriptionId: String, leaseOwnerId: String) {
    val claimed =
        suspendTransaction(database) {
          exec(
                  """
                  INSERT INTO $tableName (subscription_id, owner_id, expires_at)
                  VALUES (?, ?, now() + make_interval(secs => ?))
                  ON CONFLICT (subscription_id) DO UPDATE
                    SET owner_id = EXCLUDED.owner_id, expires_at = EXCLUDED.expires_at
                    WHERE $tableName.expires_at <= now()
                       OR $tableName.owner_id = EXCLUDED.owner_id
                  RETURNING owner_id
                  """
                      .trimIndent(),
                  listOf(
                      VarCharColumnType() to subscriptionId,
                      VarCharColumnType() to leaseOwnerId,
                      DoubleColumnType() to leaseSeconds),
                  StatementType.SELECT) {
                    it.get(0, String::class.java)
                  }
              ?.firstOrNull()
        }
    if (claimed != null) return
    val held =
        suspendTransaction(database) {
          leases.selectAll().where { leases.subscriptionId eq subscriptionId }.firstOrNull()
        }
    throw SubscriptionOwnershipUnavailable(
        subscriptionId,
        held?.get(leases.ownerId) ?: "another owner",
        held?.get(leases.expiresAt) ?: Clock.System.now())
  }

  private suspend fun renew(subscriptionId: String, leaseOwnerId: String) {
    val renewed =
        suspendTransaction(database) {
          exec(
                  """
                  UPDATE $tableName SET expires_at = now() + make_interval(secs => ?)
                  WHERE subscription_id = ? AND owner_id = ? AND expires_at > now()
                  RETURNING owner_id
                  """
                      .trimIndent(),
                  listOf(
                      DoubleColumnType() to leaseSeconds,
                      VarCharColumnType() to subscriptionId,
                      VarCharColumnType() to leaseOwnerId),
                  StatementType.SELECT) {
                    it.get(0, String::class.java)
                  }
              ?.firstOrNull()
        }
    if (renewed == null) throw SubscriptionOwnershipLost(subscriptionId)
  }

  private suspend fun release(subscriptionId: String, leaseOwnerId: String) {
    run {
      suspendTransaction(database) {
        leases.deleteWhere {
          (leases.subscriptionId eq subscriptionId) and (leases.ownerId eq leaseOwnerId)
        }
      }
    }
  }

  private inner class PostgresSubscriptionLease(
      private val subscriptionId: String,
      private val leaseOwnerId: String,
  ) : SubscriptionLease {
    override val renewalInterval: Duration = this@SubscriptionOwnershipPostgres.renewalInterval

    override val fence: LeaseFence = PostgresLeaseFence(tableName, subscriptionId, leaseOwnerId)

    override suspend fun renew() {
      this@SubscriptionOwnershipPostgres.renew(subscriptionId, leaseOwnerId)
    }

    override suspend fun release() {
      this@SubscriptionOwnershipPostgres.release(subscriptionId, leaseOwnerId)
    }
  }
}

class SubscriptionOwnershipUnavailable(
    subscriptionId: String,
    ownerId: String,
    expiresAt: kotlin.time.Instant,
) :
    SubscriptionOwnershipUnavailableException(
        "Subscription $subscriptionId is owned by $ownerId until $expiresAt")

class SubscriptionOwnershipLost(subscriptionId: String) :
    SubscriptionOwnershipLostException("Ownership of subscription $subscriptionId was lost")

/**
 * The lease a checkpoint is saved under: [CheckpointStorePostgres] saves only while the lease's row
 * in [tableName] still names [ownerId], and holds that row for the length of the save, so that a
 * runner that has lost the subscription cannot write a checkpoint over its new owner's.
 */
internal data class PostgresLeaseFence(
    val tableName: String,
    val subscriptionId: String,
    val ownerId: String,
) : LeaseFence

internal class SubscriptionLeases(tableName: String) : Table(tableName) {
  val subscriptionId = varchar("subscription_id", 200)
  val ownerId = varchar("owner_id", 100)
  val expiresAt = timestamp("expires_at")

  override val primaryKey = PrimaryKey(subscriptionId)
}
