package cn.mits.nekogate;

import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.anvil.AnvilLoader;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Owns the embedded Minestom 1.21.11 lobby. The world is a normal Java Anvil save.
 */
final class LobbyServer implements AutoCloseable {
    private static final int DEFAULT_PORT = 25569;
    private static final int DEFAULT_LOBBY_ENTRY_PORT = 25565;
    private static final int DEFAULT_GAME_ENTRY_PORT = 25566;

    private final int lobbyEntryPort;
    private final int gameEntryPort;
    private final InetSocketAddress address;

    private LobbyServer(int lobbyEntryPort, int gameEntryPort, String bindHost, int port) {
        this.lobbyEntryPort = lobbyEntryPort;
        this.gameEntryPort = gameEntryPort;
        this.address = new InetSocketAddress(bindHost, port);
    }

    static LobbyServer start(Path dataDirectory) throws IOException {
        Files.createDirectories(dataDirectory);
        Path configPath = dataDirectory.resolve("lobby.properties");
        Properties config = new Properties();
        config.setProperty("world.path", dataDirectory.resolve("lobby").resolve("world").toString());
        config.setProperty("bind.host", "127.0.0.1");
        config.setProperty("bind.port", Integer.toString(DEFAULT_PORT));
        config.setProperty("entry.lobby-port", Integer.toString(DEFAULT_LOBBY_ENTRY_PORT));
        config.setProperty("entry.game-port", Integer.toString(DEFAULT_GAME_ENTRY_PORT));
        config.setProperty("spawn.use-world-spawn", "true");
        config.setProperty("spawn.x", "0.5");
        config.setProperty("spawn.y", "64");
        config.setProperty("spawn.z", "0.5");
        config.setProperty("spawn.yaw", "0");
        config.setProperty("spawn.pitch", "0");

        if (Files.exists(configPath)) {
            try (var input = Files.newInputStream(configPath)) {
                Properties saved = new Properties();
                saved.load(input);
                for (String key : saved.stringPropertyNames()) config.setProperty(key, saved.getProperty(key));
            }
        }
        try (var output = Files.newOutputStream(configPath)) {
            config.store(output, "NekoGate embedded lobby (Minecraft Java 1.21.11)");
        }

        Path worldPath = Path.of(config.getProperty("world.path")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(worldPath.resolve("level.dat")) || !Files.isDirectory(worldPath.resolve("region"))) {
            throw new IOException("Lobby world is missing or is not a Java Anvil save: " + worldPath
                    + " (expected level.dat and region/)");
        }

        String bindHost = config.getProperty("bind.host", "127.0.0.1").trim();
        int port = parsePort(config, "bind.port", DEFAULT_PORT);
        int lobbyPort = parsePort(config, "entry.lobby-port", DEFAULT_LOBBY_ENTRY_PORT);
        int gamePort = parsePort(config, "entry.game-port", DEFAULT_GAME_ENTRY_PORT);
        if (lobbyPort == gamePort) throw new IOException("entry.lobby-port and entry.game-port must be different");

        Pos spawn;
        if (Boolean.parseBoolean(config.getProperty("spawn.use-world-spawn", "true"))) {
            try (var input = Files.newInputStream(worldPath.resolve("level.dat"))) {
                CompoundBinaryTag root = BinaryTagIO.reader().readNamed(input, BinaryTagIO.Compression.GZIP).getValue();
                CompoundBinaryTag data = root.getCompound("Data");
                spawn = new Pos(
                        data.getInt("SpawnX", 0) + 0.5,
                        data.getInt("SpawnY", 64) + 1.0,
                        data.getInt("SpawnZ", 0) + 0.5,
                        0, 0);
            } catch (IOException invalid) {
                throw new IOException("Could not read the lobby spawn from level.dat: " + worldPath, invalid);
            }
        } else {
            try {
                spawn = new Pos(
                        Double.parseDouble(config.getProperty("spawn.x")),
                        Double.parseDouble(config.getProperty("spawn.y")),
                        Double.parseDouble(config.getProperty("spawn.z")),
                        Float.parseFloat(config.getProperty("spawn.yaw")),
                        Float.parseFloat(config.getProperty("spawn.pitch")));
            } catch (NumberFormatException invalid) {
                throw new IOException("Invalid lobby spawn coordinates in " + configPath, invalid);
            }
        }

        if (MinecraftServer.isStarted()) throw new IOException("Minestom is already running in this ViaProxy process");
        MinecraftServer server = MinecraftServer.init();
        try {
            InstanceContainer instance = MinecraftServer.getInstanceManager()
                    .createInstanceContainer(new AnvilLoader(worldPath));
            instance.enableAutoChunkLoad(true);
            instance.loadChunk(spawn.blockX() >> 4, spawn.blockZ() >> 4).join();

            MinecraftServer.getGlobalEventHandler().addListener(AsyncPlayerConfigurationEvent.class, event -> {
                event.setSpawningInstance(instance);
                event.getPlayer().setRespawnPoint(spawn);
            });
            server.start(bindHost, port);
            System.out.println("[NekoGate] Embedded 1.21.11 lobby loaded from " + worldPath
                    + " at " + bindHost + ":" + port
                    + " (entry " + lobbyPort + ", game " + gamePort + ")");
            return new LobbyServer(lobbyPort, gamePort, bindHost, port);
        } catch (RuntimeException failure) {
            if (MinecraftServer.isStarted()) MinecraftServer.stopCleanly();
            throw new IOException("Could not start embedded Minestom lobby", failure);
        }
    }

    private static int parsePort(Properties config, String key, int fallback) throws IOException {
        try {
            int port = Integer.parseInt(config.getProperty(key, Integer.toString(fallback)).trim());
            if (port < 1 || port > 65535) throw new NumberFormatException("out of range");
            return port;
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid port in lobby.properties: " + key, invalid);
        }
    }

    int lobbyEntryPort() {
        return this.lobbyEntryPort;
    }

    int gameEntryPort() {
        return this.gameEntryPort;
    }

    InetSocketAddress address() {
        return this.address;
    }

    @Override
    public void close() {
        if (MinecraftServer.isStarted()) {
            try {
                MinecraftServer.stopCleanly();
                System.out.println("[NekoGate] Embedded lobby stopped.");
            } catch (Throwable error) {
                System.err.println("[NekoGate] Failed to stop embedded lobby cleanly: " + error);
            }
        }
    }
}
