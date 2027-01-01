# NekoGate ViaProxy plugin

This project builds the NekoGate management, chat, audit, authentication, and Java extension plugin against the ViaProxy 3.5.1 API. The runtime ViaProxy distribution is downloaded separately from the official GitHub Releases by NekoProxy at startup; no ViaProxy runtime JAR is committed to this repository. The optional Login-Hall lobby is a separate ViaProxy plugin maintained in [XD1137/Login-Hall](https://github.com/XD1137/Login-Hall); it is not bundled into this JAR.

NekoProxy does not require Login-Hall. Its second TCP entry point is disabled by default and is enabled only with `--game-listen`. If Login-Hall is not installed and that option is omitted, NekoProxy keeps its original single-listener behavior.

The plugin receives local NekoGate console messages and sends a Minecraft 1.19.1-base System Chat packet through ViaVersion's VersionedPacketTransformer. ViaVersion performs client-version translation; Rust no longer guesses packet IDs or chat encodings. The in-game command tree, command dispatch, and completion packet handling are provided by the required PlayerKernel ViaProxy plugin, which now includes the shared command runtime.

## Diagnostic logs

NekoGate diagnostic logging is enabled by default and writes detailed exceptions to files instead of the terminal.

- Configuration: `plugins/NekoGate/diagnostics.properties`
- Default: `diagnostics.enabled=true`
- Active log: `plugins/NekoGate/logs/diagnostics-current.log`
- Archives: `plugins/NekoGate/logs/diagnostics-YYYYMMDD-HHmmss-SSS.zip`

The active log is compressed into a ZIP archive on clean shutdown, when it reaches 8 MiB, and on the next startup if the previous process exited unexpectedly. Each archive contains `diagnostics.log`. Disable it by setting `diagnostics.enabled=false`.

Packet-injection failures include the full Java stack trace and context such as player, client/backend protocol, packet type, and connection states. Extension enable/disable and event-listener failures are also captured. Each established connection records its initial state and which side (client or backend) closed first, both channel states, the last 24 observed packet types, and decoded backend Disconnect packet fields when available. Pipeline exceptions that reach the diagnostic observer include their full Java stack trace. Chat contents and authentication command arguments are not included in connection packet summaries. Diagnostic logging does not write to stdout/stderr.

## Build

Requires JDK 21+, Gradle, the bundled `PlayerKernel/` source tree (vendored from [XD1137/PlayerKernel](https://github.com/XD1137/PlayerKernel) through `git subtree`), and a ViaProxy runtime JAR. The PlayerKernel ViaProxy adapter is built with a Java 21 toolchain against the `ViaProxy.jar` it will run with; build it from the repository root before NekoGate:

    gradle -p PlayerKernel -PviaProxyJar="$(pwd)/ViaProxy.jar" :viaproxy-adapter:build
    gradle -p viaproxy-plugin clean build

`-PviaProxyJar` must be the absolute path to the runtime `ViaProxy.jar` (or otherwise resolve correctly from the PlayerKernel project). The NekoGate plugin compiles against the official ViaProxy 3.5.1 API from the ViaVersion Maven repository and downloads that compile-time JAR itself; it does not build PlayerKernel. By default it locates the adapter at `../PlayerKernel/viaproxy-adapter/build/libs/PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar` relative to `viaproxy-plugin`; use `-PplayerKernelJar=...` to override that path.

The resulting JARs are:

- `viaproxy-plugin/build/libs/nekogate-viaproxy-plugin.jar`
- `PlayerKernel/viaproxy-adapter/build/libs/PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar`

Install both JARs in ViaProxy's `plugins/` directory. ViaProxy loads PlayerKernel first because NekoGate declares it as a required plugin dependency. The PlayerKernel adapter JAR is compile-only for NekoGate and is not shaded into NekoGate; it is the PlayerKernel ViaProxy plugin and bundles the shared command runtime. `ViaProxy-CommandAPI` is no longer installed separately. The plugin control listener binds only to loopback on port 25626.

The CI workflows build `:viaproxy-adapter` from the vendored `PlayerKernel/` source tree with `-PviaProxyJar`, then install both JARs; they do not check out an external PlayerKernel repository.

## Player activity audit log

On first startup, the plugin creates `plugins/NekoGate/config.properties` with activity logging disabled:

```properties
logging.enabled=false
logging.chat=true
logging.server_chat=true
logging.system_messages=true
logging.whispers=true
logging.commands=true
logging.connections=true
logging.locations=true
# Enable rate-limited diagnostics for rejected system-chat NBT payloads.
# NBT safety checks are always active, even when this is false.
debug.nbt=false
# Enable login packet diagnostics after /login.
debug.login=false
```

Set `logging.enabled=true` and restart ViaProxy to enable it. Set `debug.nbt=true` to print rate-limited `[NekoGate][NBT-DIAG]` details when a system-chat NBT payload is rejected; it defaults to `false` to keep normal logs quiet. This option controls diagnostics only: the NBT size, array-length, nesting, and tag-count safety checks always remain active. Set `debug.login=true` to print rate-limited `[NekoGate][LOGIN-DIAG]` events and packet counters after a player's `/login` command; it defaults to `false`. This controls diagnostic output only and does not affect command forwarding or activity auditing. Restart ViaProxy after changing either debug setting. Player-originated chat, backend player-chat broadcasts, backend system messages, whispers, player-issued commands, connection events, and in-game location logging can be toggled independently. System messages retain their serialized text-component payload and the action-bar/overlay flag. Whisper commands such as `/msg`, `/tell`, `/w`, and `/whisper` are recorded with sender, recipient, and message; incoming vanilla whisper system messages are also marked as received whispers when their translation key is present. Backend chat is observed from clientbound player-chat packets while at least one tunnel client is connected; repeated copies delivered to multiple tunnel clients are deduplicated. The backend sender UUID and cached player name, original message, and message timestamp are stored when available. Events are appended as JSON Lines to `plugins/NekoGate/player-activity.jsonl`; existing records are preserved across restarts.

Join and leave events include the last observed dimension, X/Y/Z coordinates, and yaw/pitch when available. Dimension changes are logged as separate `dimension_change` events. Coordinates are observed from client movement packets; the initial join location may only become available after the client sends its first movement packet. Unsupported or unavailable fields are omitted. Location logging stores session and dimension-change snapshots, not every movement packet.

Chat messages are stored verbatim, and command entries represent commands observed at the proxy rather than confirmed backend execution. Backend player-chat entries use the sender UUID because the clientbound player-chat packet does not carry a plain sender-name field. Protect the log file and establish an appropriate retention policy.


## Java Extension API (API v1.8)

NekoGate can load trusted third-party Java extensions from:

    plugins/NekoGate/extensions/

Place extension JARs in that directory and restart ViaProxy. Extensions are discovered with Java's `ServiceLoader`; each JAR must contain:

    META-INF/services/cn.mits.nekogate.api.NekoGateExtension

The file contains the fully qualified class name of each extension provider (one per line). Providers implement `NekoGateExtension` and receive the public `NekoGateAPI` instance in `onEnable`. `onDisable` is called during shutdown. Event subscriptions should be closed in `onDisable`.

### Build the API

Requires JDK 17+ and Gradle:

    gradle -p viaproxy-plugin apiJar

The standalone compile-time API artifact is:

    viaproxy-plugin/build/libs/nekogate-api-1.0.0.jar

Compile your extension against this JAR (for example, Gradle `compileOnly`) and do not shade or bundle it into your extension. The API package is versioned independently using `NekoGateAPI.API_VERSION`.

### Available services and events

- `api.players().onlinePlayers()` and `find(nameOrUuid)` return player snapshots.
- `api.players().sendMessage(name, message)`, `sendTitle(name, title, subtitle, fadeIn, stay, fadeOut)`, and `kick(name, reason)` expose basic player actions. Title timings are in ticks.
- `NekoGateEvents.PlayerJoin` exposes `entryPort()`, the local proxy port the client used to connect. The original two-argument constructor remains available for source compatibility; unavailable ports are reported as `-1`.
- `api.events().subscribe(EventType.class, listener)` subscribes to events and returns an `AutoCloseable` subscription.
- `api.audit().log(type, fields)` appends a custom `extension:<type>` JSONL record to the player activity log. The global `logging.enabled` setting must be enabled.
- Core events: `PlayerJoin`, `PlayerQuit`, `Chat`, `ServerChat`, `Command`, `SystemMessage`, and `Whisper`.

Example listener:

```java
public final class WelcomeExtension implements NekoGateExtension {
    private NekoGateAPI.Subscription subscription;

    @Override
    public void onEnable(NekoGateAPI api) {
        subscription = api.events().subscribe(NekoGateEvents.PlayerJoin.class, event -> {
            api.players().sendMessage(event.player().name(), "Welcome!");
            api.audit().log("welcome_sent", Map.of("player", event.player().name()));
        });
    }

    @Override
    public void onDisable() {
        if (subscription != null) subscription.close();
    }
}
```


### Registering a command

Commands are registered during `onEnable` and should be unregistered during `onDisable`:

```java
public final class HelloExtension implements NekoGateExtension {
    private NekoGateAPI.Subscription command;

    @Override
    public void onEnable(NekoGateAPI api) {
        command = api.commands().register(
            "hello",
            "example.hello",
            "Sends a greeting",
            context -> context.reply("Hello, " + context.player().name() + "!")
        );
    }

    @Override
    public void onDisable() {
        if (command != null) command.close();
    }
}
```

Players run this command as `/hello`. Arguments are available through `context.arguments()`; quoted arguments are supported. The command is intercepted only when an extension has registered that name. Unregistered commands continue to the backend as usual.

### Client-side command completion

Extension commands registered with `api.commands().register(...)` are bridged into PlayerKernel's shared command registry (`dev.xd1137.playerkernel.viaproxy.command`). The shared runtime owns the Declare Commands packet codec, merges proxy commands with the backend Brigadier tree, and handles command execution and completion requests. NekoGate's permission service is installed as the shared API permission resolver, so players without the required permission do not receive extension command roots in their command tree or tab suggestions.

The NekoGate extension API currently exposes literal subcommand metadata through the `register(..., List<String> subcommands, ...)` overload. The bridge publishes those literals and accepts the remaining input as an argument string for the existing extension executor. Rich typed arguments and custom dynamic suggestions are available to consumers using PlayerKernel's command API directly; they are not yet exposed by the NekoGate extension API.

NekoGate's built-in `/ng` syntax is also declared through the shared command tree. Execution of authentication subcommands remains in NekoGate's connection-aware authentication handler. The `start` and `exit` branches deliberately have no shared executor and pass through to Login-Hall, which continues to own lobby/game transfers. Backend command trees are preserved; unsupported parser layouts are forwarded unchanged by the shared API.

### Registering a console command

Extensions can also add commands to the NekoProxy process console. These commands are separate from Minecraft player commands and are available through stdin and the authenticated local TCP console:

```java
public final class StatusExtension implements NekoGateExtension {
    private NekoGateAPI.Subscription command;

    @Override
    public void onEnable(NekoGateAPI api) {
        command = api.consoleCommands().register(
            "status",
            "Show a short proxy status",
            context -> context.reply("Online players: " + api.players().onlinePlayers().size())
        );
    }

    @Override
    public void onDisable() {
        if (command != null) command.close();
    }
}
```

Run `status` in the NekoProxy console. Remaining tokens are available through `context.arguments()`; quoted arguments are supported, and `context.input()` returns the original command line. Use `context.reply(...)` to print output. Registered commands are listed by `help`. Command names are case-insensitive and must not conflict with built-in console commands. Registrations should be closed in `onDisable`.

### Permission configuration

On startup NekoGate creates `plugins/NekoGate/permissions.properties`. Permissions are denied by default: the generated file contains comments only and grants no player any extension permission.

Manage full access from either Rust console entry (standard input or the local TCP console at `127.0.0.1:25625`):

```text
op Steve
deop Steve
```

`op` grants the `*` permission node and `deop` removes that grant. Both commands work for online or offline player names; UUIDs are accepted when the player is offline or when targeting a UUID directly. For an online player identified by UUID, the stored key is their current player name. Changes are written immediately and take effect without restarting ViaProxy. These commands are not registered as Minecraft in-game commands and cannot be run by players.

The file also supports manual permission grants by player name (case-insensitive) or UUID:

```properties
# Exact permission
Steve=example.hello

# Namespace wildcard
Alex=example.*
```

Multiple nodes are comma-separated. A `namespace.*` grant includes all permission nodes under that namespace. Manual file edits are loaded at ViaProxy startup; restart ViaProxy after editing.
Extensions run inside the ViaProxy process with the same operating-system permissions as NekoGate. Only install JARs from sources you trust. API major version remains 1; this release adds the command and permission services compatibly.
