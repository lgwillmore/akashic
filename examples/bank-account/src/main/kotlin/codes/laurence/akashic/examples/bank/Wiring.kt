package codes.laurence.akashic.examples.bank

import codes.laurence.akashic.backend.kurrent.BackendProviderKurrent
import codes.laurence.akashic.backend.kurrent.CheckpointKurrent
import codes.laurence.akashic.backend.kurrent.CheckpointKurrentSerializer
import codes.laurence.akashic.backend.postgres.BackendProviderPostgres
import codes.laurence.akashic.backend.postgres.CheckpointStoreProviderPostgres
import codes.laurence.akashic.backend.postgres.DBMigrationManagerEventSourcing
import codes.laurence.akashic.backend.postgres.EventSubscriptionProviderPostgresNotify
import codes.laurence.akashic.backend.postgres.PostgresNotifyConfig
import codes.laurence.akashic.backend.postgres.PostgresNotifyListener
import codes.laurence.akashic.backend.postgres.PostgresPollingConfig
import codes.laurence.akashic.backend.postgres.SnapshotStoreProviderPostgres
import codes.laurence.akashic.backend.postgres.SubjectKeyStorePostgres
import codes.laurence.akashic.backend.postgres.SubscriptionOwnershipPostgres
import codes.laurence.akashic.core.aggregate.AggregateCachePolicy
import codes.laurence.akashic.core.backends.BackendProvider
import codes.laurence.akashic.core.backends.builders.aggregates.aggregateStack
import codes.laurence.akashic.core.backends.builders.subscriptions.subscriptionRunner
import codes.laurence.akashic.core.checkpoint.Checkpoint
import codes.laurence.akashic.core.checkpoint.CheckpointLong
import codes.laurence.akashic.core.event.subscription.SubscriptionOptions
import codes.laurence.akashic.crypto.AesGcmKeyWrapper
import codes.laurence.akashic.crypto.SubjectKeyStore
import codes.laurence.akashic.crypto.SubjectKeyStoreInMemory
import codes.laurence.akashic.crypto.SubjectVault
import io.kurrent.dbclient.KurrentDBClient
import io.kurrent.dbclient.KurrentDBConnectionString
import io.r2dbc.pool.PoolingConnectionFactoryProvider
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryOptions
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig

/** Everything the account service runs, built the same way on any backend. */
class AccountApplication<CHECKPOINT : Checkpoint>(
    backend: BackendProvider<CHECKPOINT>,
    generationOf: (CHECKPOINT?) -> String,
) {
  private val stack =
      backend.aggregateStack(AccountDefinition) {
        caching(AggregateCachePolicy(maximumEntries = 10_000, confirmUnwritten = true))
        snapshots(AccountSnapshots)
      }

  val accounts = stack.service
  val balances = AccountBalancesProjection<CHECKPOINT>()

  private val runners =
      listOf(
          backend.subscriptionRunner(stack.subscriptionSource, stack.snapshotMaintainer!!),
          backend.subscriptionRunner(stack.subscriptionSource, balances),
          backend.subscriptionRunner(
              stack.subscriptionSource, TransferProcessor(accounts, generationOf)) {
                reconnectDelay(1.seconds)
              },
      )

  suspend fun start() {
    runners.forEach { it.start() }
  }

  /** Runners close before the source they read from. */
  suspend fun close() {
    runners.forEach { it.close() }
    stack.subscriptionSource.close()
  }
}

fun migratePostgres(jdbcUrl: String, user: String, password: String) {
  DBMigrationManagerEventSourcing(jdbcURL = jdbcUrl, dbUser = user, dbPassword = password).migrate()
}

/** The pooled connection factory the stores share, and the Exposed database built on it. */
class PostgresConnection(val connectionFactory: ConnectionFactory, val database: R2dbcDatabase)

/** Stores run over R2DBC; the pool keeps a few connections open for appends, reads and leases. */
fun connectPostgres(r2dbcUrl: String, user: String, password: String): PostgresConnection {
  val options =
      ConnectionFactoryOptions.parse(r2dbcUrl)
          .mutate()
          .option(ConnectionFactoryOptions.USER, user)
          .option(ConnectionFactoryOptions.PASSWORD, password)
          .option(PoolingConnectionFactoryProvider.MAX_SIZE, 8)
          .build()
  val connectionFactory = ConnectionFactories.get(options)
  val database =
      R2dbcDatabase.connect(
          connectionFactory = connectionFactory,
          databaseConfig = R2dbcDatabaseConfig { connectionFactoryOptions = options },
      )
  return PostgresConnection(connectionFactory, database)
}

fun postgresBackend(database: R2dbcDatabase): BackendProviderPostgres =
    BackendProviderPostgres(
        database = database,
        subscriptionOwnershipProvider = SubscriptionOwnershipPostgres(database),
    )

/**
 * Subscriptions woken by `LISTEN`/`NOTIFY`: one listener connection per process, held for the life
 * of the application, and a slow fallback poll in case a notification is lost while it reconnects.
 */
class PostgresNotifyBackend(postgres: PostgresConnection) {
  val listener = PostgresNotifyListener(postgres.connectionFactory)
  val provider =
      BackendProviderPostgres(
          database = postgres.database,
          subscriptionProvider =
              EventSubscriptionProviderPostgresNotify(
                  postgres.database,
                  listener,
                  PostgresNotifyConfig(fallbackPollInterval = 5.seconds),
              ),
          subscriptionOwnershipProvider = SubscriptionOwnershipPostgres(postgres.database),
      )

  /** After the runners and sources that read through it. */
  suspend fun close() = listener.close()
}

fun postgresBackendTuned(database: R2dbcDatabase): BackendProviderPostgres =
    BackendProviderPostgres(
        database = database,
        subscriptionConfig =
            PostgresPollingConfig(
                pollInterval = 50.milliseconds,
                options = SubscriptionOptions(maxBatchSize = 500, channelCapacity = 2),
            ),
        subscriptionOwnershipProvider =
            SubscriptionOwnershipPostgres(database, leaseDuration = 15.seconds),
    )

/**
 * One vault per deployment. The key store holds each customer's data key, wrapped by the wrapping
 * key, which comes from a secret store and never touches the database. A cloud KMS replaces
 * [AesGcmKeyWrapper] by implementing `KeyWrapper`.
 */
fun subjectVault(keyStore: SubjectKeyStore, wrappingKey: ByteArray): SubjectVault =
    SubjectVault(keyStore, AesGcmKeyWrapper(keyId = "wrapping-key-1", key = wrappingKey))

fun postgresVault(database: R2dbcDatabase, wrappingKey: ByteArray): SubjectVault =
    subjectVault(SubjectKeyStorePostgres(database), wrappingKey)

fun memoryVault(wrappingKey: ByteArray): SubjectVault =
    subjectVault(SubjectKeyStoreInMemory(), wrappingKey)

fun postgresGeneration(checkpoint: CheckpointLong?): String =
    "checkpoint:${checkpoint?.id ?: "beginning"}"

/**
 * The client takes KurrentDB's own connection string, which carries the nodes or the discovery
 * name, the credentials, TLS, deadlines and keepalive. Keep it with the application's secrets.
 */
fun kurrentClient(
    connectionString: String = "kurrentdb+discover://kurrent.internal:2113?tls=true"
): KurrentDBClient =
    KurrentDBClient.create(KurrentDBConnectionString.parseOrThrow(connectionString))

fun kurrentBackend(client: KurrentDBClient, database: R2dbcDatabase): BackendProviderKurrent =
    BackendProviderKurrent(
        client = client,
        snapshotStoreProvider = SnapshotStoreProviderPostgres(database),
        checkpointStoreProvider =
            CheckpointStoreProviderPostgres(database, CheckpointKurrentSerializer()),
        subscriptionOwnershipProvider = SubscriptionOwnershipPostgres(database),
    )

fun kurrentGeneration(checkpoint: CheckpointKurrent?): String =
    checkpoint?.position?.let { "checkpoint:${it.commitUnsigned}:${it.prepareUnsigned}" }
        ?: "checkpoint:beginning"

fun postgresApplication(database: R2dbcDatabase) =
    AccountApplication(postgresBackend(database), ::postgresGeneration)

fun kurrentApplication(client: KurrentDBClient, database: R2dbcDatabase) =
    AccountApplication(kurrentBackend(client, database), ::kurrentGeneration)
