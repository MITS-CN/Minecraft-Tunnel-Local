# Ecosystem compatibility matrix

This file records the intended compatibility baseline for the first-party NekoGate repositories. It is a maintenance contract, not a claim that every Minecraft protocol combination has been end-to-end tested.

| Repository / component | Host API / ViaProxy | Java | Notes |
|---|---|---:|---|
| Minecraft-Tunnel-Local / NekoGate ViaProxy plugin | ViaProxy 3.5.0+ | 17 | Publishes `cn.mits:nekogate-api:1.6.0`. |
| PlayerKernel | ViaProxy 3.5.0+ | 21 | Required compile/runtime plugin dependency for NekoGate, vendored under `PlayerKernel/`; its ViaProxy adapter is built with a Java 21 toolchain and provides the integrated shared command runtime. |
| MusicPlay | ViaProxy 3.5.0+ | 17 | Uses the shared command runtime provided through PlayerKernel. |
| Login | NekoGate Extension API 1.6+ | 17 | Resolves `cn.mits:nekogate-api:1.6.0`. |
| Name-tag | NekoGate Extension API 1.6+ | 17 | Resolves `cn.mits:nekogate-api:1.6.0`; API is not bundled. |
| NekoGate-LobbyBridge | NekoGate Extension API 1.6+ | 17 | Resolves `cn.mits:nekogate-api:1.6.0`; API is not bundled. |
| Login-Hall | ViaProxy 3.5.0+ | 25 | Publishes `cn.mits:login-hall-api:1.1.0`. |
| Login-Hall-NPC | Login-Hall SPI 1.1+ | 25 | Resolves `cn.mits:login-hall-api:1.1.0`; API is not bundled. |
| Login-Hall-AdminTools | Login-Hall SPI 1.1+ | 25 | Resolves `cn.mits:login-hall-api:1.1.0`; API is not bundled. |
| skins | Login-Hall SPI 1.1+ | 25 | Resolves `cn.mits:login-hall-api:1.1.0`; API is not bundled. |

## Why Java 17, 21, and 25 are all present

The ViaProxy-side core and its lightweight extensions target Java 17. The required PlayerKernel ViaProxy adapter uses a Java 21 toolchain and Java 21 bytecode, so running NekoGate with PlayerKernel requires Java 21 or newer. The embedded Login-Hall family currently uses Minestom `2026.05.17-1.21.11` and targets Java 25. Do not lower those projects to Java 17 by changing only the Gradle toolchain; first verify that the selected Minestom release and all runtime dependencies are Java 17 compatible.

## API publication and classloading

Publish each API artifact to the local Maven repository before building its dependent extensions:

```sh
# From the Minecraft-Tunnel-Local checkout
gradle -p viaproxy-plugin publishToMavenLocal

# From the Login-Hall checkout
gradle publishToMavenLocal
```

The API artifacts are compile-time dependencies supplied by the host at runtime. Dependent plugin JARs must not package duplicate API classes. NekoGate compiles against the PlayerKernel ViaProxy adapter as `compileOnly` and does not shade it. Extensions perform a runtime version check and fail fast when the host API is too old.

## Verification status

The first-party CI jobs build the repositories and run the tests currently present. The NekoGate workflows build PlayerKernel from the vendored `PlayerKernel/` source tree in this repository and do not depend on an external PlayerKernel checkout. CI build success does not replace live compatibility tests across every Minecraft client/server protocol pair, Windows named-pipe security tests, or Linux/macOS Unix-socket integration tests.
