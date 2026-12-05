# KurrentDB

`akashic-backend-kurrent` stores events in [KurrentDB](https://www.kurrent.io/) streams and subscribes through its
native subscriptions.

```kotlin
dependencies {
    implementation("codes.laurence.akashic:akashic-backend-kurrent:%akashic_version%")
}
```

## What it covers

KurrentDB holds the events and serves the subscriptions. Snapshots, checkpoints and subscription leases need another
store, and the usual choice is PostgreSQL through `akashic-backend-postgres`. `BackendProviderKurrent` takes those as
providers:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="kurrentClient,kurrentBackend"}

The checkpoint store is the PostgreSQL one with a `CheckpointKurrentSerializer`, because a KurrentDB position is a
commit and prepare pair, not a row ID. Run the PostgreSQL migrations as described in [](backend-postgresql.md); the
events table is simply unused.

The provider implements `BackendProvider<CheckpointKurrent>`, and the application code is the same:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="kurrentApplication"}

## Mix capabilities yourself

`BackendProviderComposed` assembles a provider from any five capability providers, for combinations the two shipped
providers do not cover:

```kotlin
val backend =
    BackendProviderComposed(
        eventStore = EventStoreProviderKurrent(client),
        subscriptions = EventSubscriptionProviderKurrent(client),
        snapshots = SnapshotStoreProviderPostgres(database),
        checkpoints = CheckpointStoreProviderPostgres(database, CheckpointKurrentSerializer()),
        subscriptionOwnership = SubscriptionOwnershipPostgres(database),
    )
```

## Streams

Each aggregate has one stream, named `akashic-<length>-<aggregate type>-<aggregate ID>`, where the length is that of
the aggregate type. The account `acc-1` lives in `akashic-7-Account-acc-1`. The stored event type is the name from
your `EventTypeNames`, and the command, correlation and causation references are stored as event metadata.

The `akashic-` prefix is the default `streamPrefix` of `BackendProviderKurrent`, `EventStoreProviderKurrent` and
`EventSubscriptionProviderKurrent`. Global subscriptions filter `$all` on it, so an application whose streams already
carry another prefix passes that prefix to both providers; changing a deployment's prefix orphans its existing streams.

## How appends work

A command is one `appendToStream` call to the aggregate's stream, with the prepared event IDs and the expected
revision. There is no read before the write and no auxiliary stream or index. KurrentDB deduplicates on event ID, so
resubmitting a prepared append is safe.

A refused expected revision is a conflict at once. If the call fails any other way, the backend resubmits the same
append once. If the outcome is still unclear, `handle`
returns `OutcomeUnknown` with the prepared append; see [](command-results.md). A request the client itself cancels,
as it does when it is shut down, is `OutcomeUnknown` too, and not a cancellation of the caller.

## Subscriptions

An aggregate source subscribes to the streams of one aggregate type, and a global source to every Akashic stream.
An event whose type is not among the source's `EventTypeNames` is passed over, which is how a global source reads
only the types it was given.

Every Kurrent subscription is filtered on the server by stream prefix, so the server reads past events that are not
the subscription's. It reports how far it has read, and the backend delivers that position in order with the events;
events of a type the source was not given count as read the same way. A runner saves the position as the
checkpoint, so a subscription whose own events are rare does not, after a restart, read again everything written
since its last one. `KurrentSubscriptionConfig.readThroughInterval` sets how often the server reports, in windows of
32 events passed over: the default of 32 is a checkpoint about every thousand.

The server's "caught up" and "fell behind" are read in order with its events, so a subscription is `Live` only when
the server last said so. When the server drops a subscription, what it had already sent is delivered and the
subscription then ends with the server's reason, which a runner logs before it reconnects. An event that cannot be
decoded ends it the same way, after the events before it.

`KurrentSubscriptionConfig` carries the shared `SubscriptionOptions` for batch size and buffering. Build idempotency
generations from the position:

```kotlin
```
{src="src/main/kotlin/codes/laurence/akashic/examples/bank/Wiring.kt" include-symbol="kurrentGeneration"}

## Client lifecycle

You create the `KurrentDBClient` and you close it. Akashic has no connection settings of its own: build the client
from KurrentDB's connection string with `KurrentDBConnectionString.parseOrThrow`, which carries the nodes or the
discovery name, the credentials, TLS and its certificate, the default deadline, the keepalive and the node
preference. The string holds the password, so keep it with the application's secrets and out of logs.

Close the client after the runners and sources that use it:

```kotlin
application.close()
client.shutdown()
```
