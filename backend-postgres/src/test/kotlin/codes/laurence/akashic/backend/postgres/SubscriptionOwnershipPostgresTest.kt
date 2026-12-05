package codes.laurence.akashic.backend.postgres

import kotlinx.coroutines.runBlocking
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
}
