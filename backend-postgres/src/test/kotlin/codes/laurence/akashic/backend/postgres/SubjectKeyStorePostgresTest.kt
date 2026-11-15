package codes.laurence.akashic.backend.postgres

import codes.laurence.akashic.crypto.SubjectKeyStoreContract
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SubjectKeyStorePostgresTest : PostgresTestCase() {
  @Test
  fun `meets the key store contract`() {
    runBlocking { SubjectKeyStoreContract.verify(SubjectKeyStorePostgres(database)) }
  }
}
