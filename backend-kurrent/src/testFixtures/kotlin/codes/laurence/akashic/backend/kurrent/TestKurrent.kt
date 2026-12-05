package codes.laurence.akashic.backend.kurrent

import io.kurrent.dbclient.KurrentDBClient
import io.kurrent.dbclient.KurrentDBConnectionString

// Defaults match docker-compose.yml at the repository root.
val TEST_KURRENT_HOST: String = System.getenv("AKASHIC_TEST_KURRENT_HOST") ?: "localhost"
val TEST_KURRENT_PORT: Int = System.getenv("AKASHIC_TEST_KURRENT_PORT")?.toInt() ?: 22113

fun testKurrentClient(): KurrentDBClient =
    KurrentDBClient.create(
        KurrentDBConnectionString.parseOrThrow(
            "kurrentdb://$TEST_KURRENT_HOST:$TEST_KURRENT_PORT?tls=false"))
