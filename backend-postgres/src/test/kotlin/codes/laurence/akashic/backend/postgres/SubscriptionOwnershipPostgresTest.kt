package codes.laurence.akashic.backend.postgres

import assertk.assertThat
import assertk.assertions.isEqualTo
import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.checkpoint.CheckpointLongSerializer
import codes.laurence.akashic.core.event.subscription.SubscriptionOwnershipLostException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class SubscriptionOwnershipPostgresTest : PostgresTestCase() {
  @Test
  fun `lease renews excludes another owner and releases`() {
    val owner = SubscriptionOwnershipPostgres(database, instanceId = "owner-one")
    val contender = SubscriptionOwnershipPostgres(database, instanceId = "owner-two")

    runBlocking {
      val lease = owner.acquire("subscription-ownership-test")
      lease.renew()

      assertThrows<SubscriptionOwnershipUnavailable> {
        contender.acquire("subscription-ownership-test")
      }
      assertThrows<SubscriptionOwnershipUnavailable> {
        owner.acquire("subscription-ownership-test")
      }

      lease.release()
      contender.acquire("subscription-ownership-test").release()
    }
  }

  @Test
  fun `an expired lease is taken, and its old owner can neither renew it nor save a checkpoint`() {
    val subscription = "subscription-fenced"
    val stalled = SubscriptionOwnershipPostgres(database, instanceId = "stalled")
    val successor = SubscriptionOwnershipPostgres(database, instanceId = "successor")
    val checkpoints = CheckpointStorePostgres(database, CheckpointLongSerializer())

    runBlocking {
      val old = stalled.acquire(subscription)
      checkpoints.save(subscription, CheckpointLong(1), old.fence)
      expire(subscription)

      val new = successor.acquire(subscription)
      checkpoints.save(subscription, CheckpointLong(5), new.fence)

      assertThrows<SubscriptionOwnershipLostException> { old.renew() }
      assertThrows<SubscriptionOwnershipLostException> {
        checkpoints.save(subscription, CheckpointLong(2), old.fence)
      }
      assertThat(checkpoints.load(subscription)).isEqualTo(CheckpointLong(5))
      new.renew()
    }
  }

  @Test
  fun `a lease that has run out and that nobody has taken still saves its owner's checkpoint`() {
    val subscription = "subscription-expired-unclaimed"
    val owner = SubscriptionOwnershipPostgres(database, instanceId = "owner")
    val checkpoints = CheckpointStorePostgres(database, CheckpointLongSerializer())

    runBlocking {
      val lease = owner.acquire(subscription)
      expire(subscription)

      checkpoints.save(subscription, CheckpointLong(3), lease.fence)

      assertThat(checkpoints.load(subscription)).isEqualTo(CheckpointLong(3))
    }
  }

  @Test
  fun `a lease is good for its duration by the database's clock`() {
    val subscription = "subscription-duration"
    val owner =
        SubscriptionOwnershipPostgres(database, instanceId = "owner", leaseDuration = 1.seconds)
    val contender = SubscriptionOwnershipPostgres(database, instanceId = "contender")

    runBlocking {
      owner.acquire(subscription)
      assertThrows<SubscriptionOwnershipUnavailable> { contender.acquire(subscription) }

      delay(1200.milliseconds)

      contender.acquire(subscription).release()
    }
  }

  private suspend fun expire(subscriptionId: String) {
    suspendTransaction(database) {
      exec(
          "UPDATE event_sourcing.subscription_leases SET expires_at = now() - interval '1 second' " +
              "WHERE subscription_id = '$subscriptionId'")
    }
  }
}
