# Building NekoGate

## Requirements

- Rust stable toolchain
- JDK 17 or newer for the base NekoProxy/NekoGate build
- JDK 25 or newer only if you also install the optional Login-Hall plugin
- PowerShell on Windows, or Python 3.7+ on Linux/macOS for the ViaProxy updater
- Internet access to GitHub Releases on first launch (or an existing runtime JAR)
- The sibling `ViaProxy-CommandAPI` repository, built before NekoGate

## Prepare dependencies

From the NekoProxy repository root:

```sh
git clone https://github.com/XD1137/ViaProxy-CommandAPI.git ../ViaProxy-CommandAPI
gradle -p ../ViaProxy-CommandAPI clean build
mkdir -p plugins
cp ../ViaProxy-CommandAPI/build/libs/ViaProxy-CommandAPI-0.1.0-SNAPSHOT.jar plugins/
```

On Windows PowerShell:

```powershell
git clone https://github.com/XD1137/ViaProxy-CommandAPI.git ..\\ViaProxy-CommandAPI
gradle -p ..\\ViaProxy-CommandAPI clean build
New-Item -ItemType Directory -Force .\\plugins | Out-Null
Copy-Item ..\\ViaProxy-CommandAPI\\build\\libs\\ViaProxy-CommandAPI-0.1.0-SNAPSHOT.jar .\\plugins\\
```

The CommandAPI repository currently uses its `main` branch. Build it before building NekoGate; the plugin build checks for the compile-time JAR and reports a direct setup error if it is missing.

The NekoGate plugin compiles against the official ViaProxy **3.5.1** API. The runtime ViaProxy JAR is not stored in this repository.

At startup, NekoProxy checks the latest stable release from the official [ViaProxy GitHub Releases](https://github.com/ViaVersion/ViaProxy/releases). On first launch it downloads the Java 17+ JAR into the runtime directory as `ViaProxy.jar`; later launches check for updates, cached for 24 hours.

The updater verifies the GitHub-provided SHA-256 digest, file size, and ViaProxy main class before installation. It backs up an existing JAR before replacement and retains the previous JAR if an update fails. If no valid JAR exists, startup stops with an actionable error.

Set `NEKOGATE_DISABLE_VIAPROXY_AUTO_UPDATE=1` to disable update checks. When disabled, a valid `ViaProxy.jar` must already exist in the runtime directory.

## Build and run

From the repository root:

```sh
cargo fmt --check
cargo build --release
cargo run --release -- --listen 0.0.0.0:25569 --target 127.0.0.1:25565
```

Replace the target with the address of your actual Minecraft backend. A backend on local port 25565 requires moving the public proxy listener to another port, as shown above. The program refuses to start without an explicit target; it will not silently send traffic to an unrelated public server or loop back into its own listener.

By default, NekoProxy starts only its original `--listen` TCP entry point (`0.0.0.0:25565`). It does not bind port `25566` and does not require Login-Hall. The optional second game entry is enabled only when explicitly requested:

```sh
cargo run --release -- --game-listen 0.0.0.0:25566
```

Use this option together with the standalone [Login-Hall plugin](https://github.com/XD1137/Login-Hall). Install its JAR in the ViaProxy `plugins/` directory; that optional plugin requires Java 25+. Without the plugin and without `--game-listen`, the original single-entry proxy mode remains in effect.

On startup, the NekoGate Gradle build script compiles the plugin and installs its JAR. It does not build the sibling CommandAPI project automatically; that dependency must be built and installed as described above.

The plugin exposes a local IPC endpoint for the Rust control console: a Windows named pipe or a Unix domain socket. This IPC carries only NekoGate/ViaProxy management messages; Minecraft client and backend traffic remains TCP.

## Publish the extension API

The core API is published as Maven coordinate `cn.mits:nekogate-api:1.6.0`. Before building extensions that consume the API, publish it to the local Maven repository:

```sh
gradle :viaproxy-plugin:publishToMavenLocal
```

Extension builds should declare `mavenLocal()` and `compileOnly 'cn.mits:nekogate-api:1.6.0'`; they must not package the API classes in their own JARs. CI workflows should check out this repository and run `publishToMavenLocal` before building dependent extensions.

## Chat injection

The plugin creates protocol-aware chat packets through ViaVersion's transformation pipeline. Cross-version injection should be validated against the supported client protocol matrix before production deployment.
