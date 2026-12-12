# Building NekoGate

## Requirements

- Rust stable toolchain
- JDK 17 or newer for the base NekoProxy/NekoGate build
- JDK 25 or newer only if you also install the optional Login-Hall plugin
- ViaProxy 3.5.0 JAR named `ViaProxy.jar` in the repository root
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

Place the ViaProxy 3.5.0 distribution at `./ViaProxy.jar`. The current startup path uses the local JAR and does not automatically download or update ViaProxy. The old updater scripts are not part of startup.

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
gradle -p viaproxy-plugin publishToMavenLocal
```

Extension builds should declare `mavenLocal()` and `compileOnly 'cn.mits:nekogate-api:1.6.0'`; they must not package the API classes in their own JARs. CI workflows should check out this repository and run `publishToMavenLocal` before building dependent extensions.

## Chat injection

The plugin creates protocol-aware chat packets through ViaVersion's transformation pipeline. Cross-version injection should be validated against the supported client protocol matrix before production deployment.
