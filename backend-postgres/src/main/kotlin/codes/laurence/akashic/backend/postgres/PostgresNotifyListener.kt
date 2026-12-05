package codes.laurence.akashic.backend.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.r2dbc.postgresql.api.PostgresqlConnection
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Wrapped
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.withContext

/**
 * One `LISTEN` connection shared by every notify-driven subscription source in a process.
 *
 * [AggregateEventStorePostgres] sends `NOTIFY` on the events table's channel after each append,
 * with the aggregate type as payload. The listener counts notifications, in total and per aggregate
 * type, and subscriptions wait on those counters instead of sleeping between polls.
 *
 * The connection opens on the first [wakes] call, holds its slot in [connectionFactory] for the
 * life of the listener, and reconnects after [reconnectDelay] when it drops. Every reconnect bumps
 * all counters so subscriptions re-read what they may have missed meanwhile. Close it after the
 * sources that use it, as part of application shutdown.
 */
class PostgresNotifyListener(
    private val connectionFactory: ConnectionFactory,
    tableConfig: EventTableConfig = EventTableConfig(),
    private val reconnectDelay: Duration = 5.seconds,
) {
  val channel: String =
      requireNotNull(tableConfig.notifyChannel) {
        "EventTableConfig.notifyChannel is null: appends to ${tableConfig.tableName} send no notifications"
      }

  private val logger = KotlinLogging.logger("PostgresNotifyListener.$channel")
  private val scope =
      CoroutineScope(
          SupervisorJob() + Dispatchers.Default + CoroutineName("PostgresNotifyListener-$channel"))
  private val started = AtomicBoolean(false)
  private val closed = AtomicBoolean(false)

  private val all = MutableStateFlow(0L)
  private val byPayload = ConcurrentHashMap<String, MutableStateFlow<Long>>()
  private val listening = MutableStateFlow(false)

  /**
   * True while a `LISTEN` connection is open. Subscriptions fall back to polling while it is not.
   */
  val isListening: StateFlow<Boolean> = listening.asStateFlow()

  /**
   * A counter that changes on every notification carrying [payload], or on any notification when
   * [payload] is null. Starts the connection on first use.
   */
  fun wakes(payload: String? = null): StateFlow<Long> {
    check(!closed.get()) { "PostgresNotifyListener is closed" }
    if (started.compareAndSet(false, true)) scope.launch { run() }
    return if (payload == null) all.asStateFlow()
    else byPayload.getOrPut(payload) { MutableStateFlow(0L) }.asStateFlow()
  }

  suspend fun close() {
    closed.set(true)
    scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
    listening.value = false
  }

  private suspend fun run() {
    while (true) {
      try {
        listenOnce()
        logger.warn { "Notification stream ended; reconnecting" }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logger.warn(e) { "LISTEN connection failed; reconnecting in $reconnectDelay" }
      }
      listening.value = false
      bumpAll()
      delay(reconnectDelay)
    }
  }

  private suspend fun listenOnce() {
    val connection = connectionFactory.create().awaitSingle()
    try {
      val postgres = connection.unwrapPostgresql()
      postgres.createStatement("LISTEN \"$channel\"").execute().asFlow().collect { result ->
        result.rowsUpdated.awaitFirstOrNull()
      }
      listening.value = true
      // Anything committed while no connection was listening is read on this bump.
      bumpAll()
      postgres.notifications.asFlow().collect { notification ->
        all.update { it + 1 }
        notification.parameter?.let { payload -> byPayload[payload]?.update { it + 1 } }
      }
    } finally {
      // Closed though this coroutine is being cancelled, or the connection and its slot in the pool
      // are left behind; and a close that fails does not hide why listening ended.
      withContext(NonCancellable) { runCatching { connection.close().awaitFirstOrNull() } }
    }
  }

  private fun bumpAll() {
    all.update { it + 1 }
    byPayload.values.forEach { counter -> counter.update { it + 1 } }
  }

  private fun Connection.unwrapPostgresql(): PostgresqlConnection {
    var current: Any = this
    while (current !is PostgresqlConnection) {
      current =
          (current as? Wrapped<*>)?.unwrap()
              ?: error("${this::class.qualifiedName} does not wrap a PostgreSQL connection")
    }
    return current
  }
}
