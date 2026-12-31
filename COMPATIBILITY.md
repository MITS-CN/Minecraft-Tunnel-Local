# Ecosystem compatibility matrix

This file records the intended compatibility baseline for the first-party NekoGate repositories. It is a maintenance contract, not a claim that every Minecraft protocol combination has been end-to-end tested.

| Repository / component | Host API / ViaProxy | Java | Notes |
|---|---|---:|---|
| Minecraft-Tunnel-Local / NekoGate ViaProxy plugin | ViaProxy 3.5.1+ | 17 | Publishes `cn.mits:nekogate-api:1.8.0`; embeds CommandsAPI for in-process use. |
| ViaProxy-CommandAPI (legacy) | ViaProxy 3.5.0+ | 17 | No longer required by NekoGate; retained only for existing consumers until they migrate. |
| MusicPlay | ViaProxy 3.5.0+ / ViaProxy-CommandAPI | 17 | Still uses the standalone API; migrate its build and plugin dependency to NekoGateChat before retiring the legacy project. |
| Login | NekoGate Extension API 1.6+ | 17 | Resolves `cn.mits:nekogate-api:1.6.0`. |
| Name-tag | NekoGate Extension API 1.6+ | 17 | Resolves `cn.mits:nekogate-api:1.6.0`; API is not bundled. |
| NekoGate-LobbyBridge | NekoGate Extension API 1.6+ | 17 | Resolves `cn.mits:nekogate-api:1.6.0`; API is not bundled. |
| Login-Hall | ViaProxy 3.5.0+ | 25 | Publishes `cn.mits:login-hall-api:1.1.0`. |
| Login-Hall-NPC | Login-Hall SPI 1.1+ | 25 | Resolves `cn.mits:login-hall-api:1.1.0`; API is not bundled. |
| Login-Hall-AdminTools | Login-Hall SPI 1.1+ | 25 | Resolves `cn.mits:login-hall-api:1.1.0`; API is not bundled. |
| skins | Login-Hall SPI 1.1+ | 25 | Resolves `cn.mits:login-hall-api:1.1.0`; API is not bundled. |

## Why Java 17 and 25 are both present

The ViaProxy-side core and its lightweight extensions target Java 17. The embedded Login-Hall family currently uses Minestom `2026.05.17-1.21.11` and targets Java 25. Do not lower those projects to Java 17 by changing only the Gradle toolchain; first verify that the selected Minestom release and all runtime dependencies are Java 17 compatible.

## API publication and classloading

Publish each API artifact to the local Maven repository before building its dependent extensions:

```sh
# From the Minecraft-Tunnel-Local checkout
gradle -p viaproxy-plugin publishToMavenLocal

# From the Login-Hall checkout
gradle publishToMavenLocal
```

The API artifacts are compile-time dependencies supplied by the host at runtime. Dependent plugin JARs must not package duplicate API classes. Extensions perform a runtime version check and fail fast when the host API is too old.

## Verification status

The first-party CI jobs build the repositories and run the tests currently present. CI build success does not replace live compatibility tests across every Minecraft client/server protocol pair, Windows named-pipe security tests, or Linux/macOS Unix-socket integration tests.
