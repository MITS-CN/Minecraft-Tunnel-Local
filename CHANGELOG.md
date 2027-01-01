# Changelog

## Unreleased

### Fixed
- Preserve Minecraft Transfer handshake intent through the Rust relay so Login-Hall can route transfer reconnects on a single public port.
- Give each distinct LAN peer a stable loopback source address toward ViaProxy, preventing its IP-keyed temporary transfer redirects from colliding across LAN clients.
- Clarify that Login-Hall same-port mode does not require the optional second game listener.

### Added
- Bundle PlayerKernel under `PlayerKernel/` via `git subtree` (upstream `main` history preserved), and build its ViaProxy adapter from the embedded source tree in CI and local scripts without a sibling checkout.
- Add optional Login-Hall entry routing. The second TCP listener is disabled by default and is enabled explicitly with `--game-listen`; installations without Login-Hall keep the original single-listener behavior.

### Added
- Add console-only `op` and `deop` commands to grant or revoke persistent NekoGate extension operator access.
- Keep extension permissions denied by default; the generated permission file contains no pre-authorized players.
- Add opt-out NekoGate authentication performance diagnostics for queue wait, Argon2, SQLite, reply dispatch, heap/GC metrics, and slow synchronous extension stages. Credentials and account names are never logged.

### Fixed
- Remove embedded dependency signature metadata when building the shaded ViaProxy plugin JAR, preventing Java from rejecting the plugin with `Invalid signature file digest for Manifest main attributes`.
