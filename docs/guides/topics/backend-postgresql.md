# PostgreSQL

`akashic-backend-postgres` stores events, snapshots, checkpoints, subscription leases and subject keys in PostgreSQL, using
[Exposed](https://github.com/JetBrains/Exposed) over R2DBC, so no store call blocks a thread.

```kotlin
dependencies {
    implementation("codes.laurence.akashic:akashic-backend-postgres:%akashic_version%")
}
```

It brings `akashic-core` and `exposed-r2dbc` as API dependencies, and at runtime the PostgreSQL R2DBC driver, Liquibase
and the PostgreSQL JDBC driver that Liquibase migrates through.

## Create the tables

The module ships Liquibase change sets for an `event_sourcing` schema with five tables: `events`,
`subscription_checkpoints`, `snapshots`, `subscription_leases` and `subject_keys` (the key store for
[personal data](personal-data.md)). Apply them at startup:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="migratePostgres"}

Its Liquibase bookkeeping tables are suffixed `_EVENT_SOURCING`, so it can share a database with your application's
own Liquibase migrations.

## Build the provider

`BackendProviderPostgres` takes an Exposed `R2dbcDatabase` and the lease implementation:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="postgresBackend"}

It implements `BackendProvider<CheckpointLong>`, so `aggregateStack`, `aggregateService` and `subscriptionRunner` work
as they do in memory:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="postgresApplication"}

Connect through `r2dbc-pool` (the `r2dbc:pool:postgresql://` URL prefix), since every append, read and lease renewal
takes a connection from the pool for one short transaction. Keep the connection factory as well as the database: the
notify listener below needs it.

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="connectPostgres"}

## How appends work

An append is one transaction that checks the stream's current version and inserts the events. A unique index on
aggregate type, aggregate ID and version enforces optimistic concurrency, and a unique index on event ID makes an
exact resubmission detectable. There is no separate receipt table.

Appends take a transaction-scoped advisory lock per events table. Row IDs therefore commit in order, and a
subscriber can never pass an ID that is still uncommitted. The lock is the two-key form with a first key of
akashic's own (`0x616B6173`), so it shares no key with an advisory lock the application takes itself. The cost is that appends to one events table are
serialized. Each append also sends `NOTIFY` on the table's channel (`event_sourcing_events` by default, set by
`EventTableConfig.notifyChannel`) with the aggregate type as payload, delivered when the transaction commits.

## Subscriptions

A subscription reads the events table in row-ID order; the checkpoint is the row ID (`CheckpointLong`). Two
implementations decide when to read again once everything committed has been delivered.

A read that fails, the database being away or an event that cannot be decoded, ends the subscription with its
cause. The source does not retry by itself: the runner reconnects after its `reconnectDelay`.

### Polling

The default. Each subscription sleeps `pollInterval` between empty reads. Nothing to wire beyond the database, at the
cost of one small query per subscription per interval.

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="postgresBackendTuned"}

| Setting | Default | Meaning |
|---------|---------|---------|
| `pollInterval` | 20 ms | Delay between polls when no events are waiting |
| `options.maxBatchSize` | 200 | Largest batch handed to a subscriber |
| `options.channelCapacity` | 1 | Batches buffered ahead of the subscriber |

### Notify

A `PostgresNotifyListener` holds one `LISTEN` connection per process and counts the notifications appends send.
Aggregate subscriptions wake only for their own aggregate type, global subscriptions for any append, so an idle
system runs no queries and a committed event reaches its subscribers within a round trip. Pass
`EventSubscriptionProviderPostgresNotify` to `BackendProviderPostgres` as its subscription provider:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="PostgresNotifyBackend"}

The listener opens its connection on first use and takes it from the connection factory you pass, so size a pool for
one more connection or give it an unpooled factory. If the connection drops, it reconnects after `reconnectDelay`
(5 seconds) and wakes every subscription, which re-reads from its last position. Until then subscriptions fall back
to reading every `fallbackPollInterval`, which bounds the delay of a lost notification. Close the listener after the
runners and sources that depend on it.

| Setting | Default | Meaning |
|---------|---------|---------|
| `fallbackPollInterval` | 1 s | Longest wait between reads should a notification be lost |
| `options.maxBatchSize` | 200 | Largest batch handed to a subscriber |
| `options.channelCapacity` | 1 | Batches buffered ahead of the subscriber |

Setting `EventTableConfig.notifyChannel` to null stops appends notifying. Polling subscriptions are unaffected; a
`PostgresNotifyListener` refuses such a configuration.

## Leases

`SubscriptionOwnershipPostgres` keeps one row per subscriber ID in `subscription_leases`. A lease lasts 30 seconds and
is renewed every 10 by default. If an instance stops without releasing its lease, another takes over when it
expires, so `leaseDuration` is the longest a subscriber sits idle after a crash.

Expiry is judged by the database's clock alone, so instances whose clocks differ agree on when a lease ends. A renewal
that does not answer within the renewal interval counts as a lease lost. A checkpoint is saved under its lease: in the
same transaction `CheckpointStorePostgres` reads and holds the lease's row, and refuses the save when another runner
has taken the subscription. A runner that stalled past its lease, or whose renewal hung, therefore cannot move the
checkpoint back under the new owner. This needs the checkpoints and the leases in one database, which
`BackendProviderPostgres` gives. What the subscriber itself did before its save was refused is not undone: delivery
stays at least once.

The `LISTEN` connection has no keepalive of its own. Set the driver's TCP keepalive on the connection factory
(`tcpKeepAlive`), or a connection that dies silently leaves subscriptions on the fallback poll until it is noticed.

## Custom table names

`EventTableConfig`, `SnapshotTableConfig` and `CheckpointTableConfig` rename tables and columns when you manage the
schema yourself, and `SubscriptionOwnershipPostgres` takes a `tableName`. The shipped migrations create the default
names.
