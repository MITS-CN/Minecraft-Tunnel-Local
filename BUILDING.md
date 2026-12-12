# Building NekoGate

## Requirements

- Rust stable toolchain
- JDK 17 or newer for the base NekoProxy/NekoGate build\n- JDK 25 or newer only if you also install the optional Login-Hall plugin
- PowerShell on Windows, or Python 3.7+ on Linux/macOS (for the ViaProxy updater)
- A ViaProxy JAR in the project working directory (optional when the updater can reach GitHub)

## Build and run

From the repository root in PowerShell:

```powershell
cargo build --release
cargo run --release -- --log-level DEBUG
```

By default, NekoProxy starts only its original `--listen` TCP entry point (`0.0.0.0:25565`). It does not bind port `25566` and does not require Login-Hall. The optional second game entry is enabled only when explicitly requested:

```sh
cargo run --release -- --game-listen 0.0.0.0:25566
```

Use this option together with the standalone [Login-Hall plugin](https://github.com/XD1137/Login-Hall). Install its JAR in the ViaProxy `plugins/` directory; that optional plugin requires Java 25+. Without the plugin and without `--game-listen`, the original single-entry proxy mode remains in effect.

Before starting ViaProxy, NekoGate checks the latest successful official ViaProxy CI build. If a newer build is available, it downloads the artifact, verifies the GitHub-provided SHA-256 digest, validates the JAR, backs up the old JAR, and replaces it. The check is cached for 24 hours. If the network is unavailable, the existing JAR is kept. Set `NEKOGATE_DISABLE_VIAPROXY_AUTO_UPDATE=1` to disable this behavior.

On first launch, NekoGate automatically downloads Gradle 9.1.0 when it is not already cached, verifies the official SHA-256 checksum, builds the plugin, and copies it into the ViaProxy `plugins` directory. You do not need to install Gradle or add it to PATH. The Gradle distribution is cached under the user's local cache directory. A compatible JDK (17 or newer) is still required.

The plugin exposes a local IPC endpoint for the Rust control console: a Windows named pipe (`\\\\.\\pipe\\nekogate-control`) or a Unix domain socket (`plugins/NekoGate/nekogate-control.sock`). No TCP control port is opened.

## Chat injection

The `say` command is handled inside ViaProxy. The plugin creates a System Chat packet using the 1.19.1 protocol model and asks ViaVersion's `VersionedPacketTransformer` to translate and send it for each connected client. This avoids maintaining client-version-specific packet IDs or serializers in Rust.
