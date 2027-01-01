# PlayerKernel

PlayerKernel is an independent Minecraft backend-session runtime.

The goal is to create, own, and manage backend sessions alongside an existing client session. A PlayerKernel session must have its own protocol state, packet pipeline, identity/login context, lifecycle, and packet I/O. It must not take ownership of or overwrite the primary client's ViaProxy session.

## Design principles

- **Independent session ownership:** every backend session owns its backend channel and protocol/session state.
- **No implicit client forwarding:** receiving a packet on a kernel session does not automatically forward it to the primary client.
- **Protocol-aware events:** packet events retain direction, connection state, protocol version, packet ID, mapped packet type, decoded packet (when available), and raw payload.
- **Unknown packets remain useful:** an absent packet decoder must not discard the packet ID or raw payload.
- **Event-loop safety:** the ViaProxy/Netty adapter is responsible for dispatching session I/O on the owning channel event loop.
- **Explicit lifecycle:** connect, login, configuration, play, disconnect, and failure are observable state transitions.
- **Test the core without a Minecraft server:** API and lifecycle behavior should have unit tests; protocol integration is tested separately.

## Current verified foundation

Experiments in the separate Temporary-test repository established that:

1. ViaProxy's client-to-proxy and proxy-to-server channels are distinct.
2. A second ProxyConnection can be bound to the existing client channel while opening its own backend channel, without replacing the primary connection's session attribute.
3. The secondary connection can complete an independent STATUS request/ping round-trip.
4. An offline-mode secondary session can complete LOGIN and CONFIGURATION and switch its own packet registry to PLAY.
5. ViaCodec translates packets on the secondary pipeline. The remaining gameplay packet gaps were traced to NetMinecraft's decoder registry coverage, not a missing ViaCodec pass.
6. NetMinecraft's UnknownPacket retains the packet ID and complete raw payload. The default registry does not yet decode most gameplay packet classes.

These experiments validated the low-level ViaProxy construction and protocol path. The public PlayerKernel session API now exists, and the opt-in live-handoff route has since been exercised with real clients and backends in an isolated loopback environment. The supported claim is deliberately narrow: offline-mode, local-file player state that was already flushed, with a prepared destination and the documented limitations below. This is not a claim that arbitrary gameplay packets or player state are universally safe to mirror or migrate.

## Development stages

Completed:
1. Transport-neutral packet/session API and unit tests.
2. ViaProxy adapter using the verified secondary-connection construction path.
3. Packet event dispatch for decoded packets and raw/unknown packets.
4. Explicit session lifecycle, session creation, subscriptions, and outbound packet APIs.
5. Shared ViaProxy command runtime with Brigadier tree merging, dispatch, permission checks, and contextual completion, integrated into the PlayerKernel plugin and artifact.
6. Compile and validate LOGIN/CONFIGURATION on the formal adapter against the pinned ViaProxy runtime and real backends.
7. Exercise opt-in live handoff, including translated legacy-client PLAY traffic, sustained post-handoff play, explicit refusal on unsafe state, and rollback/reconciliation on failed attachment, against real isolated backends and clients.
8. Document the verified runtime combinations, evidence, build requirements, and compatibility boundaries below and in `scripts/real-loopback/README.md`.

The handoff remains an experimental offline loopback capability rather than a production migration service. World terrain, online-mode accounts, general mod/quest state, and arbitrary live server internals are outside its supported scope.

## Session core

The transport-neutral session model currently includes:

- `BackendEndpoint`: validated host/port value object.
- `BackendSession`: stable session ID, endpoint, lifecycle state, protocol state, and failure cause.
- `SessionLifecycleState`: NEW, CONNECTING, CONNECTED, CLOSING, CLOSED, and FAILED.
- Lifecycle and protocol state are independent. A connected session advances through HANDSHAKING to STATUS or LOGIN, then LOGIN to CONFIGURATION to PLAY.

The session model does not depend on a socket implementation. The transport SPI connects it to a ViaProxy-backed implementation without adding ViaProxy or Netty dependencies to the core.

## Transport SPI

The core transport boundary consists of:

- `BackendTransport<P>`: asynchronously opens a connection to a `BackendEndpoint`.
- `BackendConnection<P>`: sends serverbound packet envelopes, closes the owned connection, and reports whether it is open.
- `PacketReceiver<P>`: receives clientbound packet envelopes from that backend.
- `BackendSessionRuntime<P>`: owns one session's transport connection, validates session identity and packet direction, and publishes inbound packets through the session event dispatcher.

The runtime is covered by fake-transport tests, including asynchronous connect, inbound/outbound packet flow, connect failure, unexpected remote close, and close-during-connect.

## Application session API

`BackendSessionRuntime.handle()` returns a transport-neutral `BackendSessionHandle<P>`
for application code. The handle exposes:

- stable session ID and backend endpoint;
- lifecycle state, protocol state, connection status, and failure cause;
- `subscribe(Consumer<PacketEnvelope<P>>)` for clientbound packets, with an overload that accepts a callback-failure handler;
- `send(PacketEnvelope<P>)` for serverbound packets;
- `closeAsync()` for orderly shutdown.

`BackendSessionRegistry<P>` provides thread-safe registration and lookup by session ID,
a snapshot of active handles, and `closeAll()` for shutdown. It does not expose or transfer
ownership of the underlying transport connection. Listener exceptions are isolated from packet I/O; applications can supply an error handler per subscription.

The ViaProxy adapter publishes its active session registry through
`PlayerKernelViaProxyPlugin.sessions()`. An application can find a handle by ID,
subscribe to its inbound packets, inspect its state, and send packets through the handle.
Packet envelopes must belong to that session, be marked `SERVERBOUND`, and match the
secondary connection's current protocol version and protocol state. Packet forwarding to the
primary client is deliberately not implicit.

## Creating ViaProxy backend sessions

The ViaProxy adapter exposes a reusable session manager:

```java
ViaProxyBackendSession session =
        PlayerKernelViaProxyPlugin.manager().createOfflineSession(
                primaryProxyConnection,
                new BackendEndpoint("127.0.0.1", 25570),
                "WorkerBot"
        );

session.subscribe(envelope -> {
    // Inspect clientbound packets from this independent backend session.
    System.out.println(envelope.protocolState() + " " + envelope.packetType());
});

session.connect().whenComplete((ignored, error) -> {
    if (error != null) {
        error.printStackTrace();
        return;
    }
    System.out.println("Secondary LOGIN hello sent");
});

// Send a NetMinecraft Packet after the relevant protocol phase is active:
// session.send(packet);

// Close this session without closing the primary client connection.
session.closeAsync();
```

`createOfflineSession(primary, playerName)` targets the primary connection's current
backend. The overload accepting `BackendEndpoint` selects another host and port.
The secondary connection currently inherits the primary ViaProxy connection's
negotiated server protocol version; use a target backend with a compatible protocol.
Each session has its own offline-mode username/UUID. This API does not copy the
primary player's authenticated identity and intentionally closes if the target
requires online-mode encryption.

The returned `ViaProxyBackendSession` is initially unconnected. Install packet
subscriptions and optional primary-packet routes first, then call `connect()`.
`connect()` (and `ready()`) completes after the secondary TCP connection and initial
LOGIN hello are sent; it does not mean the server has completed LOGIN or CONFIGURATION. Observe
`lifecycleState()` and `protocolState()` for those later transitions. `send(Packet)`
creates an envelope from the secondary channel's current NetMinecraft registry.
`send(PacketEnvelope<Packet>)` is available when an application needs explicit
packet metadata or raw-payload handling.

A route can be installed before connecting; forwarding starts only after both sessions reach PLAY:

```java
// Install the route before connecting so no early client packets are missed.
PacketRoutingSubscription route = session.routePrimaryPackets(
        packet -> shouldMirrorToWorker(packet),
        Throwable::printStackTrace
);
session.connect();
```

The router inserts a dedicated outbound tap on the primary backend channel before its
packet handler. It observes serverbound packets after ViaProxy's primary packet handlers
have processed them. Matching client-to-server packets continue to the original backend
and a separately serialized
copy is sent to the selected secondary session. It does not steal packets from the
primary connection, share mutable Packet instances between event loops, or forward
secondary server responses to the primary client. Secondary clientbound packets remain
available through `session.subscribe(...)`. Close the returned route subscription to
stop forwarding; closing the session also removes all its routes. No packets are routed
unless an application explicitly installs a route. Primary keepalive replies are excluded automatically because the secondary session maintains its own keepalive exchange. Filters should also account for other session-specific packets such as signed chat or teleport confirmations.


The plugin currently retains its automatic `PKProbe` session on each client login
as an integration smoke test. Applications can create additional named sessions
through the manager. The manager closes all sessions when the ViaProxy plugin is
disabled.

## Integrated command runtime

The ViaProxy adapter now hosts the shared command API that previously lived in
the standalone ViaProxy-CommandAPI runtime plugin. There is one artifact to
install: `PlayerKernel-ViaProxy-<version>.jar` contains the PlayerKernel core,
the ViaProxy adapter, and the command API under
`dev.xd1137.playerkernel.viaproxy.command`. Do not install the legacy
ViaProxy-CommandAPI jar alongside it.

`PlayerKernelViaProxyPlugin` owns the command service lifecycle. On enable it
initializes the API and registers the command tree and dispatch packet hooks;
on disable it removes those hooks, shuts down the API, and clears transient
command sessions. Dependent plugins must not call `CommandAPI.initialize()` or
`CommandAPI.shutdown()` themselves. They declare PlayerKernel as a ViaProxy
dependency in `viaproxy.yml`:

```yaml
depends:
  - "PlayerKernel"
```

ViaProxy wires the dependent plugin's class loader to PlayerKernel so
`CommandAPI.get()` resolves the same initialized instance. The equivalent
typed entry point is `PlayerKernelViaProxyPlugin.commands()`. Dependent plugins
compile against `PlayerKernel-ViaProxy-<version>.jar` with a compile-only
dependency and must not bundle it.

```java
import dev.xd1137.playerkernel.viaproxy.command.ArgumentKind;
import dev.xd1137.playerkernel.viaproxy.command.CommandRegistry;
import dev.xd1137.playerkernel.viaproxy.command.CommandSpec;
import dev.xd1137.playerkernel.viaproxy.PlayerKernelViaProxyPlugin;

// In the dependent plugin's onEnable(), after PlayerKernel is enabled:
CommandRegistry.Registration registration = PlayerKernelViaProxyPlugin.commands()
        .commands()
        .register("MyPlugin", CommandSpec.command("hello")
                .literal("echo", echo -> echo.argument("text", ArgumentKind.GREEDY_STRING, text ->
                        text.executes(context -> System.out.println(context.requireArgument("text")))))
                .build());

// In the dependent plugin's onDisable():
registration.close();
```

Root commands are checked against the resolver installed with
`CommandAPI.setPermissionProvider(...)`; unpermitted roots are neither injected
nor dispatched. `CommandAPI.dispatcher()` remains available for transport-free
dispatch and completion tests, and `CommandAPI.sessions()` stores transient
player sessions. Both registrations and runtime dispatch are covered by the
adapter's JUnit suite. Command diagnostics use the `[PlayerKernel][Commands]`
prefix; set `-Dplayerkernel.commands.debug=true` to enable packet-level tracing.

## ViaProxy adapter

The optional `:viaproxy-adapter` module binds the core transport SPI to ViaProxy's
`ProxyConnection`, `Proxy2ServerChannelInitializer`, Netty channel, and NetMinecraft
packet registry. It deliberately creates a second `ProxyConnection` on the primary
client channel without calling `setClientVersion()`, which would replace the primary
client-channel packet registry.

The adapter is excluded from the default core build. Compile it against the exact
ViaProxy runtime jar used by the local proxy installation:

```powershell
gradle -PviaProxyJar="E:\\path\\to\\ViaProxy.jar" :viaproxy-adapter:build
```

The resulting plugin jar includes the transport-neutral PlayerKernel core classes.
The adapter now creates an independent offline-mode identity and drives a second
HANDSHAKING -> LOGIN -> CONFIGURATION -> PLAY session through the core
`BackendSessionRuntime`. It handles login compression, Login Success/Acknowledged,
Known Packs, Cookie Request, Configuration KeepAlive, Finish Configuration, and
Play KeepAlive. The session remains alive in PLAY until the backend or primary client
connection closes.

The secondary NetMinecraft registry also receives isolated protocol 777
(`26.3`) decoders for `S2C_LOGIN`, `S2C_MOVE_ENTITY_ROT`, `S2C_ROTATE_HEAD`, and
`S2C_FORGET_LEVEL_CHUNK`. NetMinecraft maps these packet IDs but its default registry
does not install their decoders. The additions are installed only on the secondary
channel. The two PLAY rotation decoders preserve their raw Angle bytes and expose
degree helpers. The chunk-unload decoder reads the wire fields in order (`chunkZ`,
then `chunkX`) and exposes both coordinates. Other unregistered PLAY packets continue
through the event API as `UnknownPacket` envelopes with their mapped type (when known),
packet ID, and raw payload intact.

The independent STATUS round-trip and LOGIN/CONFIGURATION/PLAY adapter have been
exercised against the local ViaProxy runtime with isolated 1.20.1 and 1.20.4
clients, a primary backend and a second backend. The adapter CI also compiles against
the pinned ViaProxy 3.5.1 runtime. That loopback evidence is not production
qualification. Offline-mode is the supported initial path; servers requiring online
encryption authentication are detected and the secondary session is closed without
attempting to impersonate the primary player's credentials.

### Experimental live-handoff driver

`PlayerKernelViaProxyPlugin.requestHandoff(primary, target)` is an experimental
single-use driver for moving a live Java `ProxyConnection` from its current backend
(A) to a second backend (B). It is a programmatic API; NekoGate's default `PKProbe`
integration does not trigger it automatically. The core `HandoffCoordinator` owns
the lifecycle contract and is covered by deterministic unit tests with fake drivers.
The ViaProxy driver and its bounded staging buffer compile against ViaProxy 3.5.1
and the buffer policy has unit tests. Real 1.20.1 and 1.20.4 experiments established
that rebinding the backend channel can work, but rebinding alone only selects the
destination's packaged connection and protocol state.

**The handoff request is fail-closed by default.** `requestHandoff(primary, target)`
refuses with `UNSUPPORTED_PLAYER_STATE` before opening a secondary connection unless
the caller explicitly selects one of two alternatives. The default never silently
loses items, experience, effects, game mode or world state.

#### Opt-in offline playerdata snapshot (experimental)

`HandoffOptions.offlineFileSnapshot(sourcePlayerData, targetPlayerDataDirectory)` is
a deliberately narrow local-file policy for an offline-mode backend whose player
data has already been flushed by the operator. The equivalent JVM options are:

```text
-Dplayerkernel.handoff.playerStateMode=offline-file-snapshot
-Dplayerkernel.handoff.sourcePlayerData=E:\path\to\source\world\playerdata\<uuid>.dat
-Dplayerkernel.handoff.targetPlayerDataDir=E:\path\to\target\world\playerdata
```

Both absolute paths and the exact mode are required; an incomplete or unknown mode
falls back to refusal. The source is boundedly decoded and checked for a valid gzip
NBT root, supported `DataVersion`, the exact offline UUID of the authenticated
primary name, and finite position/rotation/motion values. The destination directory
must exist and its UUID file must not be loaded by the destination player yet. The
plugin stages the validated source bytes as the destination's `<uuid>.dat` only
after a target handoff request, connects the secondary, and keeps the previous
destination bytes (or the fact that no file existed) for rollback until the target
has completed LOGIN, CONFIGURATION and PLAY and is attached. A pre-attachment
failure restores those previous bytes. A successful attachment commits the staged
snapshot; later destination disconnects do not roll it back.

##### Optional vanilla statistics and advancements

The base file-snapshot policy still copies only `<uuid>.dat`. To include vanilla
progression stored outside that NBT file, explicitly add:

```text
-Dplayerkernel.handoff.includePlayerProgress=true
```

This flag is `false` by default and requires both playerdata paths above; any other
value or an incomplete configuration falls back to refusal. With it enabled, the
driver also requires the standard vanilla files
`source/world/stats/<uuid>.json` and `source/world/advancements/<uuid>.json`, using
the same source world and offline UUID. Both must exist as bounded valid UTF-8 JSON
with the verified vanilla `DataVersion` 3465 (1.20.1) or 3700 (1.20.4) structure:
statistics contain non-negative integer counters, and advancements contain
`criteria` timestamp strings plus a boolean `done` and the root `DataVersion`.
Unknown versions, malformed or duplicate keys, missing files and oversized inputs
are refused before destination files are touched.

The `.dat`, statistics and advancements files are staged as one rollback unit.
Existing destination bytes are retained in memory for each file; a pre-attachment
failure or cancellation restores every file (or deletes files that did not exist),
while a successful attachment commits all three. Staging and rollback use
per-file atomic replacement where the filesystem supports it, and each artifact
logs its own staged/committed/restored event and SHA-256 where applicable.
Other players' files are untouched. Rollback exchanges files while a destination
server may still be finishing the failed login or flushing its player save. To
cover that late write, the driver keeps the failed attachment's cleanup pending and
schedules two reconciliation passes (250 ms and a further 1 s). Each pass is bound
to the failed attempt's per-file generation and restores or removes an artifact only
when it still contains that attempt's bytes. A commit or a newer retry invalidates
the old generation, so a late pass cannot overwrite attached or newer state. The
unit tests simulate late saves for both newly created and previously existing files.
This is a bounded, best-effort reconciliation rather than a lock on the destination
server: an operator should still verify a failed target and clean it before reuse.

An isolated local 1.20.4 run moved a real client from A to B with inventory, armor,
XP, effects, statistics and advancements. B's command state matched the source
snapshot, and after play its saved statistics showed new walked distance and its
saved advancements retained every old criterion plus a newly visited biome. A
second run forced an unavailable destination after all three files were staged:
the client stayed on A and all sentinel files were restored byte-for-byte. This is
an offline loopback compatibility result, not a multi-version or production
guarantee.

For protocol 763 (1.20.1 client/source), ViaProxy completes LOGIN without a
configuration round trip. The adapter advances both its backend packet registry
and the shared client-side encoder registry to PLAY before releasing held PLAY
packets. Advancing only the backend registry leaves the client encoder on LOGIN,
which produces a truncated/extra-byte bundle error on the first destination
packets. A real 1.20.1 client loopback run confirmed continued presence on the
1.20.4 destination after the client-side registry was advanced too. The regression
test `ViaProxyBackendTransportLegacyStateTest` locks the two-registry transition.

The clean repeat run on commit `f89bfb9` is important when reading older evidence.
A previous run reused a destination still containing files from a failed attempt
and observed a source stack of 10 dirt becoming 20 on the destination. Repeating
with all three destination files absent (`replacedExisting=false`) preserved the
stack at 10, as shown both by the real 1.20.1 client's inventory and destination
RCON; it stayed at 10 after walking on B. The destination logged the client's chat
and rewrote its own playerdata and statistics. A dirty target can still contaminate
migrated state; the snapshot format is not a substitute for clean target storage.

The reconciliation follow-up was rebuilt with the adapter's Java 21 bytecode target
(class-file major version 65) and retested end to end. On a clean target the real
1.20.1 client remained on B and playable well past the reconciliation window, the
destination RCON reported the same stack of 10, and movement and chat reached B.
The repeatable procedure and artifacts are listed in
`scripts/real-loopback/README.md`.

The base policy transfers one already-persisted **player-data file**; the optional
flag above adds only the two named vanilla JSON progress files. Neither is an
atomic save or a general world migration. The destination world must already have
appropriate blocks/chunks at the migrated position, and must not have the player's
data cached or concurrently rewrite it during staging. World terrain, entities,
other progression (for example quests or mod data), online-mode accounts,
remote backends, open-container state, signed-chat history and in-flight
transactions are not synchronized by this mechanism. Keep the source quiescent or
paused around its flush; an operator must not use this as a zero-downtime backup or
duplication mechanism. Statistics and advancements are read only as snapshots; the
destination is expected to rewrite them during subsequent play. The policy is
covered by adapter unit tests and was exercised
in an isolated loopback 1.20.4 run: a real client moved from A to B with its
inventory, armor, XP and effects intact and then walked on B; a separate forced
connection failure logged pre-attachment rollback and restored the sentinel
destination bytes exactly while the client stayed on A. Those are offline local
compatibility results, not a guarantee for production servers.

The older state-destructive channel-switch experiment remains reproducible only
through `requestHandoff(primary, target, HandoffOptions.unsafePlayerStateDiscard())`
or the explicit JVM opt-in `-Dplayerkernel.handoff.unsafeStateDiscard=true`. That
switch is for **disposable test characters only**; it is not a migration and must
not be enabled for real players. It is mutually exclusive with file-snapshot mode.
Do not treat either opt-in as production-ready transparent migration.

The implemented path is:

1. Connect B through the existing managed, offline secondary session and follow its
   real LOGIN -> CONFIGURATION -> PLAY progress. A target that fails or closes
   before PLAY is never exposed to the client.
2. Hold translated clientbound PLAY packets from B before the cut. The destination's
   keepalives continue to be answered by the managed secondary runtime and are not
   duplicated to the client. At 4 MiB of held data, B's `autoRead` is paused to apply
   TCP backpressure; exceeding the 64 MiB hard limit aborts preparation.
3. Only after B reaches PLAY, schedule a gate on A's event loop that drops further
   A-to-client inbound packets, then on the client event loop rebind the private
   `NetClient.channelFuture` of the original `ProxyConnection` to B's channel.
   The client channel is not replaced or reconnected. Client serverbound packets
   consequently traverse B's normal ViaVersion outbound pipeline.
4. On B's event loop, release the held packets in order to the client and switch to
   direct forwarding. A's old `Proxy2ServerHandler` is then removed before its
   socket is closed, so its disconnect callback cannot close the live client.

Known boundaries and failure semantics:

- Java `ProxyConnection` and ViaProxy 3.5.1 internals only (a private NetClient field
  and the `handler` pipeline name). Other proxy types or changed internals fail
  closed as unsupported; this is not a general ViaProxy extension API.
- Only offline-mode primaries whose game-profile UUID is the offline UUID of their
  name are accepted, and only offline destinations. An online account would receive
  a different UUID at an offline destination, so it is refused instead of impersonated.
  The secondary uses the primary's name and derived offline UUID, not a temporary
  `PKH...` identity. Online authentication, account migration, and credential reuse
  are not implemented.
- **The default and unsafe-discard paths do not migrate player state.** A real
  creative 1.20.4 destination with empty inventory, zero experience and no effects
  replaced a survival source holding a diamond sword, golden apples, 33 cobblestone,
  diamond armor, 17 levels / 43 XP and absorption + speed. The destination server's
  authoritative state was empty while the old client HUD briefly retained the source
  effects. That experiment is recorded outside this repository as the Round 4 state
  audit. The unsafe opt-in intentionally preserves only that low-level channel-switch
  behavior. It does not clear the stale HUD, copy source world state or synchronize
  open containers, signed chat or in-flight transactions. Only the explicit
  offline-file-snapshot policy above stages authoritative player NBT, and its limits
  are described in that section.
- Failure before the cut restores forwarding to A where it is still active and
  closes B. A small gate/rebind failure window can drop some A-to-client packets.
  Failure after buffered B packets have been released to the client (or a B
  disconnect after promotion) closes the client rather than mixing two worlds.
  Rollback is therefore honest best-effort, not a guarantee of lossless recovery.
- The request is single-use per client channel. Concurrent requests and a new request
  after success are rejected; a failed request is removed so the caller may retry,
  subject to whether A is still usable. `abortPrepare` lets coordinator timeout or
  cancellation release a secondary whose PLAY result has not arrived yet.

### Adapter diagnostics

All PlayerKernel adapter diagnostics use aligned columns and a stable prefix:

```text
16:48:20.490 [PlayerKernel] SESSION  session=<uuid> player=PKProbe... event=LOGIN_SUCCESS      protocol=LOGIN -> CONFIGURATION
16:48:21.635 [PlayerKernel] SESSION  session=<uuid> player=PKProbe... event=CONFIG_FINISHED   protocol=CONFIGURATION -> PLAY
16:48:51.000 [PlayerKernel] ROUTE    session=<uuid> player=PKProbe... event=STATS             matched=12 sent=12 failed=0 pending=0
```

Lifecycle and protocol transitions are logged by default. Packet-by-packet details
are controlled by `debug.packet_trace` in `plugins/NekoGate/config.properties`.
NekoGate adds this option as `true` to new and migrated configurations; set it to
`false` to disable packet tracing. PlayerKernel fails closed (tracing disabled)
when the config file or key is unavailable. When enabled, the adapter logs inbound
PLAY packet metadata (direction, protocol state/version, packet ID,
mapped type, decoder class, and payload length) before publishing the envelope to
subscribers. It does not dump raw payload bytes or alter packet forwarding. The
protocol 777 rotation decoders additionally log entity ID, on-ground state, raw
Angle bytes, and converted degrees. This trace can be noisy on busy backends;
set `debug.packet_trace=false` outside focused diagnostics when continuous packet
metadata is not needed. Route match/send
results are also logged when routing is active. Route counters are summarized
every 30 seconds while a route is active and once more when it is removed or the
session closes.

The ViaProxy adapter is intentionally compiled against a user-supplied runtime jar
rather than a guessed Maven coordinate or a separately versioned set of ViaProxy
internals. The default Java-only core build remains independent of ViaProxy.

## Project layout

- src/main/java/dev/xd1137/playerkernel: transport-neutral API and core.
- ViaProxy-specific integration lives in the optional `viaproxy-adapter` module.
- src/test: deterministic unit tests for the core.

## Build

Requires JDK 21 and Gradle.

    gradle clean test

The project intentionally starts without a compile-time dependency on ViaProxy or NetMinecraft. This keeps the core API testable and prevents experimental reflection/runtime details from leaking into the public surface.
