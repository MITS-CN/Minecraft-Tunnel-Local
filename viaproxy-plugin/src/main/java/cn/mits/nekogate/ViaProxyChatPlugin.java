package cn.mits.nekogate;

import com.viaversion.nbt.tag.CompoundTag;
import com.viaversion.viaversion.libs.gson.JsonArray;
import com.viaversion.viaversion.libs.gson.JsonObject;
import com.viaversion.viaversion.libs.gson.JsonParser;
import com.viaversion.viaversion.api.Via;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.protocol.packet.ClientboundPacketType;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.protocol.Protocol;
import com.viaversion.viaversion.api.protocol.packet.State;
import com.viaversion.viaversion.api.protocol.packet.VersionedPacketTransformer;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import com.viaversion.viaversion.api.type.Types;
import io.netty.channel.Channel;
import net.raphimc.netminecraft.constants.ConnectionState;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.plugins.ViaProxyPlugin;
import net.raphimc.viaproxy.plugins.events.ConnectEvent;
import net.lenni0451.lambdaevents.EventHandler;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import cn.mits.nekogate.api.NekoGateAPI;
import dev.xd1137.playerkernel.viaproxy.command.CommandAPI;
import dev.xd1137.playerkernel.viaproxy.command.CommandRegistry;


import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.Set;
import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ViaProxyChatPlugin extends ViaProxyPlugin {
    private final AtomicBoolean running = new AtomicBoolean();
    private final Set<String> rejectedSessions = ConcurrentHashMap.newKeySet();
    private volatile NekoGateIpcServer ipcServer;
    private final Map<ProtocolVersion, ClientboundPacketInjection> packetInjections = new ConcurrentHashMap<>();
    private volatile Connection database;
    private final Object databaseLock = new Object();
    private volatile PlayerActivityLogger activityLogger;
    private volatile NekoGateDiagnosticLogger diagnosticLogger;
    private volatile NekoGateEventBus extensionEvents;
    private volatile NekoGateApiImpl extensionApi;
    private volatile NekoGateExtensionLoader extensionLoader;
    private volatile NekoGateAuthService authService;
    private volatile NekoGatePermissionManager permissionManager;
    private volatile NekoGateConsoleCommandManager consoleCommands;
    private volatile CommandRegistry.Registration ngCommandRegistration;

    @Override
    public void onEnable() {
        Path dataDirectory = Path.of("plugins", "NekoGate");
        this.diagnosticLogger = new NekoGateDiagnosticLogger(dataDirectory);
        this.activityLogger = new PlayerActivityLogger(dataDirectory);
        openDatabase();
        this.authService = new NekoGateAuthService(dataDirectory.resolve("auth.sqlite3"), dataDirectory.resolve("auth.properties"));
        this.extensionEvents = new NekoGateEventBus(this.diagnosticLogger);
        NekoGatePermissionManager permissions = new NekoGatePermissionManager(dataDirectory.resolve("permissions.properties"));
        this.permissionManager = permissions;
        CommandAPI sharedCommandApi = CommandAPI.get();
        sharedCommandApi.setPermissionProvider((session, permission) ->
                permissions.has(new NekoGateAPI.Player(session.id(), session.username()), permission));
        this.ngCommandRegistration = sharedCommandApi.commands()
                .register("NekoGate", NekoGateCommandTree.create());

        NekoGateApiImpl.PlayerService playerService = new NekoGateApiImpl.PlayerService() {
            @Override public List<NekoGateAPI.Player> onlinePlayers() {
                return ViaProxyChatPlugin.this.onlinePlayers();
            }
            @Override public Optional<NekoGateAPI.Player> find(String nameOrUuid) {
                return ViaProxyChatPlugin.this.findOnlinePlayer(nameOrUuid);
            }
            @Override public boolean sendMessage(String playerName, String message) {
                return ViaProxyChatPlugin.this.sendPlayerMessage(playerName, message);
            }
            @Override public boolean sendTitle(String playerName, String title, String subtitle,
                                               int fadeIn, int stay, int fadeOut) {
                return ViaProxyChatPlugin.this.sendPlayerTitle(playerName, title, subtitle, fadeIn, stay, fadeOut);
            }
            @Override public boolean kick(String playerName, String reason) {
                return ViaProxyChatPlugin.this.kickPlayer(playerName, reason);
            }
        };
        NekoGateCommandManager commands = new NekoGateCommandManager(
                permissions, playerService, this.authService, sharedCommandApi);
        this.consoleCommands = new NekoGateConsoleCommandManager();
        DisplayNameManager displayNames = new DisplayNameManager(resolveDisplayNameFile(dataDirectory), playerService);
        this.extensionApi = new NekoGateApiImpl(dataDirectory, this.extensionEvents,
                playerService, this.activityLogger::logExtensionEvent, commands, this.consoleCommands,
                permissions, displayNames, this.authService);
        this.extensionLoader = new NekoGateExtensionLoader(this.diagnosticLogger);
        this.extensionLoader.load(dataDirectory.resolve("extensions"), this.extensionApi);
        ViaProxy.EVENT_MANAGER.register(new ActivityListener());
        ViaProxy.EVENT_MANAGER.register(new NekoGateConnectionDiagnosticListener(this.diagnosticLogger));
        this.running.set(true);
        this.ipcServer = new NekoGateIpcServer(this::handleControlRequest);
        this.ipcServer.start();
        Thread bans = new Thread(this::banEnforcementLoop, "nekogate-ban-enforcement");
        bans.setDaemon(true);
        bans.start();
    }

    @Override
    public void onDisable() {
        this.running.set(false);
        NekoGateIpcServer ipc = this.ipcServer;
        this.ipcServer = null;
        if (ipc != null) ipc.close();
        NekoGateExtensionLoader loader = this.extensionLoader;
        if (loader != null) loader.close();
        this.consoleCommands = null;
        CommandRegistry.Registration ngRegistration = this.ngCommandRegistration;
        this.ngCommandRegistration = null;
        if (ngRegistration != null) ngRegistration.close();
        NekoGateAuthService auth = this.authService;
        if (auth != null) auth.close();
        NekoGateEventBus events = this.extensionEvents;
        if (events != null) events.clear();
        closeDatabase();
        NekoGateDiagnosticLogger diagnostics = this.diagnosticLogger;
        this.diagnosticLogger = null;
        if (diagnostics != null) diagnostics.close();
    }

    private static Path resolveDisplayNameFile(Path dataDirectory) {
        Path current = dataDirectory.resolve("name.josn5");
        Path legacy = Path.of("./data/name.josn5");
        if (!Files.exists(current) && Files.exists(legacy)) {
            try {
                Files.createDirectories(current.getParent());
                Files.copy(legacy, current);
                System.out.println("[NekoGate] Migrated legacy display-name config to " + current);
            } catch (IOException error) {
                System.err.println("[NekoGate] Could not migrate legacy display-name config: " + error);
            }
        }
        return current;
    }

    private void openDatabase() {
        try {
            // The JDBC driver is bundled inside this plugin; load it with the plugin classloader.
            Class.forName("org.sqlite.JDBC", true, getClass().getClassLoader());
            Path directory = Path.of("plugins", "NekoGate");
            Files.createDirectories(directory);
            this.database = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("bans.sqlite3"));
            try (Statement statement = this.database.createStatement()) {
                statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS bans (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        uuid TEXT,
                        player_name TEXT NOT NULL COLLATE NOCASE UNIQUE,
                        reason TEXT NOT NULL,
                        banned_by TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )
                    """);
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_bans_uuid ON bans(uuid)");
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not initialize NekoGate SQLite ban database", e);
        }
    }

    private void closeDatabase() {
        synchronized (databaseLock) {
            Connection db = this.database;
            this.database = null;
            if (db != null) try { db.close(); } catch (SQLException ignored) { }
        }
    }

    private String handleControlRequest(String line) {
        if (line == null || line.length() > 65536) {
            return error("empty or oversized request").toString();
        }
        try {
            JsonObject request = JsonParser.parseString(line).getAsJsonObject();
            int protocolVersion = request.has("protocolVersion") ? request.get("protocolVersion").getAsInt() : 1;
            if (protocolVersion != 1) return error("unsupported IPC protocol version: " + protocolVersion).toString();
            String action = required(request, "action");
            JsonObject response = switch (action) {
                case "say" -> say(required(request, "message"));
                case "tell" -> tell(required(request, "player"), required(request, "message"));
                case "kick" -> kick(required(request, "player"), optional(request, "reason", "Kicked by an operator"));
                case "ban" -> ban(required(request, "player"), optional(request, "reason", "Banned by an operator"));
                case "unban" -> unban(required(request, "player"));
                case "banlist" -> banList();
                case "list" -> listPlayers();
                case "op" -> setOperator(required(request, "player"), true);
                case "deop" -> setOperator(required(request, "player"), false);
                case "consoleCommand" -> dispatchConsoleCommand(required(request, "input"));
                case "consoleHelp" -> consoleCommandHelp();
                default -> error("unknown action: " + action);
            };
            return response.toString();
        } catch (Exception error) {
            return error(error.getMessage() == null ? error.toString() : error.getMessage()).toString();
        }
    }

    private JsonObject dispatchConsoleCommand(String input) {
        NekoGateConsoleCommandManager manager = this.consoleCommands;
        if (manager == null) return error("console command registry is not available");
        NekoGateConsoleCommandManager.Result result = manager.dispatch(input);
        JsonObject response = new JsonObject();
        response.addProperty("ok", result.success());
        response.addProperty("handled", result.handled());
        response.addProperty("message", result.message());
        return response;
    }

    private JsonObject consoleCommandHelp() {
        NekoGateConsoleCommandManager manager = this.consoleCommands;
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("message", manager == null ? "" : manager.help());
        return response;
    }

    private static String required(JsonObject request, String key) {
        if (!request.has(key) || request.get(key).isJsonNull()) throw new IllegalArgumentException("missing field: " + key);
        String value = request.get(key).getAsString().trim();
        if (value.isEmpty()) throw new IllegalArgumentException("empty field: " + key);
        if (value.length() > 8192) throw new IllegalArgumentException(key + " is too long");
        return value;
    }

    private static String optional(JsonObject request, String key, String fallback) {
        return request.has(key) && !request.get(key).isJsonNull()
                ? request.get(key).getAsString().trim() : fallback;
    }

    private static JsonObject error(String message) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", false);
        response.addProperty("message", message);
        return response;
    }

    private static void writeResponse(BufferedWriter writer, JsonObject response) throws IOException {
        writer.write(response.toString());
        writer.newLine();
        writer.flush();
    }

    private JsonObject setOperator(String target, boolean operator) {
        NekoGatePermissionManager permissions = this.permissionManager;
        if (permissions == null) return error("permission manager is not available");

        Optional<NekoGateAPI.Player> onlinePlayer = findOnlinePlayer(target);
        String playerKey = onlinePlayer.map(NekoGateAPI.Player::name).orElse(target);
        String uuidKey = onlinePlayer.map(player -> player.uuid() == null ? "" : player.uuid().toString()).orElse("");
        try {
            permissions.setOperator(playerKey, uuidKey, operator);
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            response.addProperty("message", (operator ? "granted OP to " : "revoked OP from ") + playerKey);
            return response;
        } catch (RuntimeException error) {
            return error("could not update OP for " + playerKey + ": " + error.getMessage());
        }
    }

    private JsonObject say(String message) {
        int[] result = broadcast(message);
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("message", "sent " + result[0] + "/" + result[1] + " players; failed=" + result[2]);
        response.addProperty("sent", result[0]);
        response.addProperty("total", result[1]);
        response.addProperty("failed", result[2]);
        return response;
    }

    private JsonObject tell(String target, String message) {
        int sent = 0;
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null || !isPlayer(connection, target)) continue;
            if (sendChat(connection, message)) sent++;
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", sent > 0);
        response.addProperty("message", sent > 0 ? "message sent to " + target : "player not found: " + target);
        return response;
    }

    private JsonObject kick(String target, String reason) {
        int kicked = 0;
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null || !isPlayer(connection, target)) continue;
            try {
                connection.kickClient(reason);
                kicked++;
            } catch (RuntimeException e) {
                System.err.println("[NekoGate] Could not kick " + target + ": " + e);
            }
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", kicked > 0);
        response.addProperty("message", kicked > 0 ? "kicked " + target : "player not found: " + target);
        response.addProperty("count", kicked);
        return response;
    }

    private JsonObject ban(String target, String reason) throws SQLException {
        String uuid = null;
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection != null && isPlayer(connection, target)) {
                var profile = connection.getGameProfile();
                if (profile != null && profile.id() != null) uuid = profile.id().toString();
                break;
            }
        }
        synchronized (databaseLock) {
            try (PreparedStatement statement = database.prepareStatement(
                    "INSERT INTO bans(uuid, player_name, reason, banned_by, created_at) VALUES(?, ?, ?, ?, ?) " +
                    "ON CONFLICT(player_name) DO UPDATE SET uuid=excluded.uuid, reason=excluded.reason, banned_by=excluded.banned_by, created_at=excluded.created_at")) {
                statement.setString(1, uuid);
                statement.setString(2, target);
                statement.setString(3, reason);
                statement.setString(4, "console");
                statement.setString(5, Instant.now().toString());
                statement.executeUpdate();
            }
        }
        JsonObject response = kick(target, "Banned: " + reason);
        response.addProperty("ok", true);
        response.addProperty("message", "ban saved for " + target + (response.get("count").getAsInt() > 0 ? "; player disconnected" : "; enforced on next connection"));
        return response;
    }

    private JsonObject unban(String target) throws SQLException {
        int removed;
        synchronized (databaseLock) {
            try (PreparedStatement statement = database.prepareStatement(
                    "DELETE FROM bans WHERE lower(player_name)=lower(?) OR uuid=?")) {
                statement.setString(1, target);
                statement.setString(2, target);
                removed = statement.executeUpdate();
            }
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", removed > 0);
        response.addProperty("message", removed > 0 ? "unbanned " + target : "no ban entry for " + target);
        return response;
    }

    private JsonObject banList() throws SQLException {
        JsonObject response = new JsonObject();
        JsonArray entries = new JsonArray();
        synchronized (databaseLock) {
            try (Statement statement = database.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT uuid, player_name, reason, banned_by, created_at FROM bans ORDER BY created_at")) {
                while (rows.next()) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("uuid", rows.getString("uuid"));
                    entry.addProperty("player", rows.getString("player_name"));
                    entry.addProperty("reason", rows.getString("reason"));
                    entry.addProperty("by", rows.getString("banned_by"));
                    entry.addProperty("created_at", rows.getString("created_at"));
                    entries.add(entry);
                }
            }
        }
        response.addProperty("ok", true);
        response.addProperty("message", entries.size() + " ban(s)");
        response.add("bans", entries);
        return response;
    }

    private JsonObject listPlayers() {
        JsonArray players = new JsonArray();
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null) continue;
            var profile = connection.getGameProfile();
            if (profile != null && profile.name() != null) players.add(profile.name());
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("message", players.size() + " player(s) online");
        response.add("players", players);
        return response;
    }

    private List<NekoGateAPI.Player> onlinePlayers() {
        List<NekoGateAPI.Player> result = new ArrayList<>();
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null || connection.getGameProfile() == null) continue;
            var profile = connection.getGameProfile();
            if (profile.name() != null) result.add(new NekoGateAPI.Player(profile.id(), profile.name()));
        }
        return List.copyOf(result);
    }

    private Optional<NekoGateAPI.Player> findOnlinePlayer(String target) {
        if (target == null || target.isBlank()) return Optional.empty();
        return onlinePlayers().stream().filter(player ->
                player.name().equalsIgnoreCase(target)
                        || (player.uuid() != null && player.uuid().toString().equalsIgnoreCase(target)))
                .findFirst();
    }

    private boolean sendPlayerMessage(String target, String message) {
        if (message == null) return false;
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection != null && isPlayer(connection, target)) return sendChat(connection, message);
        }
        return false;
    }

    private boolean sendPlayerTitle(String target, String title, String subtitle,
                                    int fadeIn, int stay, int fadeOut) {
        if (target == null || title == null || subtitle == null) return false;
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null || !isPlayer(connection, target)
                    || connection.getC2pConnectionState() != ConnectionState.PLAY
                    || connection.getP2sConnectionState() != ConnectionState.PLAY) continue;
            try {
                UserConnection user = connection.getUserConnection();
                if (user == null) return false;
                ClientboundPacketInjection injection = getClientboundPacketInjection(user);
                // The packet is injected on the backend->proxy side and is then
                // translated by ViaVersion for the real client. Its component
                // encoding must therefore match the backend protocol, not the
                // client protocol: a 1.20.1 client on a 1.21.x lobby still needs
                // the NBT component that the backend packet type expects.
                int backendProtocol = connection.getServerVersion().getVersion();
                boolean sentTimes = injection.transformer().scheduleSend(user, injection.titleAnimation(), packet -> {
                    packet.write(Types.INT, Math.max(0, fadeIn));
                    packet.write(Types.INT, Math.max(0, stay));
                    packet.write(Types.INT, Math.max(0, fadeOut));
                });
                boolean sentTitle = injection.transformer().scheduleSend(user, injection.titleText(),
                        packet -> writeTextComponent(packet, backendProtocol, title));
                boolean sentSubtitle = injection.transformer().scheduleSend(user, injection.subtitleText(),
                        packet -> writeTextComponent(packet, backendProtocol, subtitle));
                return sentTimes && sentTitle && sentSubtitle;
            } catch (RuntimeException error) {
                NekoGateDiagnosticLogger diagnostics = this.diagnosticLogger;
                if (diagnostics != null) diagnostics.error("packet_injection.title_failed", Map.of(
                        "player", target,
                        "clientProtocol", String.valueOf(connection.getClientVersion()),
                        "serverProtocol", String.valueOf(connection.getServerVersion()),
                        "packet", "SET_TITLE_TEXT/SET_SUBTITLE_TEXT/SET_TITLES_ANIMATION",
                        "clientState", String.valueOf(connection.getC2pConnectionState()),
                        "serverState", String.valueOf(connection.getP2sConnectionState())), error);
                return false;
            }
        }
        return false;
    }

    private boolean kickPlayer(String target, String reason) {
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null || !isPlayer(connection, target)) continue;
            try { connection.kickClient(reason == null ? "Kicked by an extension" : reason); return true; }
            catch (RuntimeException error) {
                System.err.println("[NekoGate] Extension kick failed: " + error);
                return false;
            }
        }
        return false;
    }

    private void banEnforcementLoop() {
        while (this.running.get()) {
            for (Channel channel : ViaProxy.getConnectedClients()) {
                ProxyConnection connection = connection(channel);
                if (connection == null || connection.isClosed()) continue;
                var profile = connection.getGameProfile();
                if (profile == null || profile.name() == null) continue;
                String sessionKey = profile.id() == null ? profile.name().toLowerCase() : profile.id().toString();
                if (this.rejectedSessions.contains(sessionKey)) continue;
                try {
                    String reason = findBanReason(profile.id() == null ? null : profile.id().toString(), profile.name());
                    if (reason != null) {
                        this.rejectedSessions.add(sessionKey);
                        connection.kickClient("Banned: " + reason);
                        System.out.println("[NekoGate] Rejected banned player " + profile.name());
                    }
                } catch (SQLException e) {
                    System.err.println("[NekoGate] Ban lookup failed: " + e);
                } catch (RuntimeException ignored) {
                    // ViaProxy may signal a normal connection close with a runtime exception.
                }
            }
            this.rejectedSessions.removeIf(key -> ViaProxy.getConnectedClients().stream()
                    .noneMatch(channel -> {
                        ProxyConnection connection = connection(channel);
                        if (connection == null || connection.getGameProfile() == null) return false;
                        var profile = connection.getGameProfile();
                        return profile.name() != null && key.equals(profile.id() == null ? profile.name().toLowerCase() : profile.id().toString());
                    }));
            try { Thread.sleep(250L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    private String findBanReason(String uuid, String playerName) throws SQLException {
        synchronized (databaseLock) {
            try (PreparedStatement statement = database.prepareStatement(
                    "SELECT reason FROM bans WHERE (uuid IS NOT NULL AND uuid=?) OR lower(player_name)=lower(?) LIMIT 1")) {
                statement.setString(1, uuid);
                statement.setString(2, playerName);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getString(1) : null;
                }
            }
        }
    }

    private static ProxyConnection connection(Channel channel) {
        if (channel == null || !channel.isActive()) return null;
        try {
            ProxyConnection connection = ProxyConnection.fromChannel(channel);
            return connection == null || connection.isClosed() ? null : connection;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isPlayer(ProxyConnection connection, String target) {
        var profile = connection.getGameProfile();
        return profile != null && profile.name() != null && profile.name().equalsIgnoreCase(target);
    }

    private int[] broadcast(String message) {
        int total = 0, sent = 0, failed = 0;
        for (Channel channel : ViaProxy.getConnectedClients()) {
            ProxyConnection connection = connection(channel);
            if (connection == null || connection.getC2pConnectionState() != ConnectionState.PLAY
                    || connection.getP2sConnectionState() != ConnectionState.PLAY) continue;
            total++;
            if (sendChat(connection, message)) sent++; else failed++;
        }
        System.out.println("[NekoGate] say delivered=" + sent + "/" + total + " failed=" + failed);
        return new int[]{sent, total, failed};
    }

    private boolean sendChat(ProxyConnection connection, String message) {
        try {
            if (connection.getC2pConnectionState() != ConnectionState.PLAY
                    || connection.getP2sConnectionState() != ConnectionState.PLAY) return false;
            UserConnection user = connection.getUserConnection();
            if (user == null) return false;
            int proxyClientProtocol = connection.getClientVersion().getVersion();
            // The synthetic packet uses the backend's packet schema and is
            // translated afterwards by ViaVersion. Encoding JSON just because
            // the real client is old breaks the 1.21.x -> 1.20.1 translation.
            int backendProtocol = connection.getServerVersion().getVersion();
            ClientboundPacketInjection injection = getClientboundPacketInjection(user);
            var transformed = injection.transformer().transform(user, injection.systemChat(), packet -> {
                writeTextComponent(packet, backendProtocol, message);
                packet.write(Types.BOOLEAN, false);
            });
            if (transformed == null) {
                NekoGateDiagnosticLogger diagnostics = this.diagnosticLogger;
                if (diagnostics != null) diagnostics.info("packet_injection.chat_cancelled", Map.of(
                        "player", String.valueOf(connection.getGameProfile() == null ? null : connection.getGameProfile().name()),
                        "clientProtocol", String.valueOf(connection.getClientVersion()),
                        "serverProtocol", String.valueOf(connection.getServerVersion())));
                return false;
            }

            ProtocolVersion viaClientProtocol = user.getProtocolInfo().protocolVersion();
            var targetPacketType = transformed.getPacketType();
            int targetPacketId = transformed.getId();
            NekoGateDiagnosticLogger diagnostics = this.diagnosticLogger;
            if (diagnostics != null) {
                diagnostics.info("packet_injection.chat_target", Map.of(
                        "player", String.valueOf(connection.getGameProfile() == null ? null : connection.getGameProfile().name()),
                        "proxyClientProtocol", Integer.toString(proxyClientProtocol),
                        "viaClientProtocol", viaClientProtocol.getName(),
                        "serverProtocol", String.valueOf(connection.getServerVersion()),
                        "sourcePacket", injection.systemChat().getName(),
                        "sourcePacketId", Integer.toString(injection.systemChat().getId()),
                        "targetPacket", targetPacketType == null ? "<raw>" : targetPacketType.getName(),
                        "targetPacketClass", targetPacketType == null ? "<raw>" : targetPacketType.getClass().getName(),
                        "targetPacketId", Integer.toString(targetPacketId)));
            }

            if (proxyClientProtocol != viaClientProtocol.getVersion()) {
                IllegalStateException mismatch = new IllegalStateException(
                        "ViaVersion client protocol " + viaClientProtocol.getVersion()
                                + " does not match ViaProxy client protocol " + proxyClientProtocol);
                if (diagnostics != null) diagnostics.error("packet_injection.chat_protocol_mismatch", Map.of(
                        "player", String.valueOf(connection.getGameProfile() == null ? null : connection.getGameProfile().name()),
                        "proxyClientProtocol", Integer.toString(proxyClientProtocol),
                        "viaClientProtocol", viaClientProtocol.getName(),
                        "serverProtocol", String.valueOf(connection.getServerVersion()),
                        "targetPacket", targetPacketType == null ? "<raw>" : targetPacketType.getName(),
                        "targetPacketId", Integer.toString(targetPacketId)), mismatch);
                return false;
            }

            // ViaBackwards maps modern SYSTEM_CHAT to legacy CHAT on pre-1.19 clients.
            // Both are valid results for a system-message injection; other packet types
            // indicate a broken transformation and must never be sent.
            if (targetPacketType != null
                    && !"SYSTEM_CHAT".equals(targetPacketType.getName())
                    && !"CHAT".equals(targetPacketType.getName())) {
                IllegalStateException mismatch = new IllegalStateException(
                        "Expected SYSTEM_CHAT or legacy CHAT after ViaVersion transformation but produced "
                                + targetPacketType.getName() + " (id=" + targetPacketId + ")");
                if (diagnostics != null) diagnostics.error("packet_injection.chat_target_mismatch", Map.of(
                        "player", String.valueOf(connection.getGameProfile() == null ? null : connection.getGameProfile().name()),
                        "clientProtocol", viaClientProtocol.getName(),
                        "serverProtocol", String.valueOf(connection.getServerVersion()),
                        "sourcePacket", injection.systemChat().getName(),
                        "targetPacket", targetPacketType.getName(),
                        "targetPacketId", Integer.toString(targetPacketId)), mismatch);
                return false;
            }

            transformed.scheduleSendRaw();
            return true;
        } catch (RuntimeException error) {
            NekoGateDiagnosticLogger diagnostics = this.diagnosticLogger;
            if (diagnostics != null) diagnostics.error("packet_injection.chat_failed", Map.of(
                    "player", String.valueOf(connection.getGameProfile() == null ? null : connection.getGameProfile().name()),
                    "clientProtocol", String.valueOf(connection.getClientVersion()),
                    "serverProtocol", String.valueOf(connection.getServerVersion()),
                    "packet", "SYSTEM_CHAT",
                    "clientState", String.valueOf(connection.getC2pConnectionState()),
                    "serverState", String.valueOf(connection.getP2sConnectionState()),
                    "messageLength", message == null ? -1 : message.length()), error);
            return false;
        }
    }

    private ClientboundPacketInjection getClientboundPacketInjection(UserConnection user) {
        ProtocolVersion serverVersion = user.getProtocolInfo().serverProtocolVersion();
        if (serverVersion == null || !serverVersion.isKnown()) {
            throw new IllegalStateException("Cannot inject packets for an unknown backend protocol version");
        }
        return this.packetInjections.computeIfAbsent(serverVersion, this::createClientboundPacketInjection);
    }

    /**
     * Backends before 1.20.2 encode chat/title components as JSON strings; the
     * NBT-based component format used by ViaVersion's trusted tag writer was
     * introduced with the 1.20.2 protocol. This is the backend packet schema,
     * independent of the real client's version, which ViaVersion translates to.
     */
    private static void writeTextComponent(PacketWrapper packet, int backendProtocol, String text) {
        if (backendProtocol < 764) {
            JsonObject component = new JsonObject();
            component.addProperty("text", text);
            packet.write(Types.STRING, component.toString());
            return;
        }
        CompoundTag component = new CompoundTag();
        component.putString("text", text);
        packet.write(Types.TRUSTED_TAG, component);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ClientboundPacketInjection createClientboundPacketInjection(ProtocolVersion serverVersion) {
        var protocolManager = Via.getManager().getProtocolManager();

        // Find the protocol registration whose input side is this backend version.
        // Its unmapped packet types are the packet types expected by the transformer.
        Protocol<?, ?, ?, ?> sourceProtocol = protocolManager.getProtocols().stream()
                .filter(protocol -> serverVersion.equals(protocol.getServerVersion()))
                .filter(protocol -> protocol.getPacketTypesProvider()
                        .unmappedClientboundType(State.PLAY, "SYSTEM_CHAT") != null)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "ViaVersion has no registered PLAY packet types for backend protocol " + serverVersion));

        var packetTypes = sourceProtocol.getPacketTypesProvider();
        ClientboundPacketType systemChat = packetTypes.unmappedClientboundType(State.PLAY, "SYSTEM_CHAT");
        ClientboundPacketType titleAnimation = packetTypes.unmappedClientboundType(State.PLAY, "SET_TITLES_ANIMATION");
        ClientboundPacketType titleText = packetTypes.unmappedClientboundType(State.PLAY, "SET_TITLE_TEXT");
        ClientboundPacketType subtitleText = packetTypes.unmappedClientboundType(State.PLAY, "SET_SUBTITLE_TEXT");

        if (titleAnimation == null || titleText == null || subtitleText == null) {
            throw new IllegalStateException("Backend protocol " + serverVersion
                    + " does not expose the packet types required for NekoGate title injection");
        }

        Class<?> packetEnumClass = systemChat instanceof Enum<?> packetEnum
                ? packetEnum.getDeclaringClass() : systemChat.getClass();
        if (!ClientboundPacketType.class.isAssignableFrom(packetEnumClass)) {
            throw new IllegalStateException("ViaVersion returned a non-enum packet type class for backend protocol "
                    + serverVersion + ": " + packetEnumClass.getName());
        }
        Class<? extends ClientboundPacketType> packetTypesClass =
                (Class<? extends ClientboundPacketType>) packetEnumClass;
        VersionedPacketTransformer<ClientboundPacketType, ?> transformer =
                (VersionedPacketTransformer<ClientboundPacketType, ?>) (VersionedPacketTransformer<?, ?>)
                        protocolManager.createPacketTransformer(serverVersion, packetTypesClass, null);

        return new ClientboundPacketInjection(transformer, systemChat,
                titleAnimation, titleText, subtitleText);
    }
    
    private record ClientboundPacketInjection(
            VersionedPacketTransformer<ClientboundPacketType, ?> transformer,
            ClientboundPacketType systemChat,
            ClientboundPacketType titleAnimation,
            ClientboundPacketType titleText,
            ClientboundPacketType subtitleText) {
    }
    private final class ActivityListener {
        @EventHandler
        public void onConnect(ConnectEvent event) {
            PlayerActivityLogger logger = activityLogger;
            if (logger == null) return;

            // Packet observation also feeds the extension API; audit-file settings
            // must not disable extension events when logging.enabled=false.
            ProxyConnection connection = event.getProxyConnection();
            PlayerActivityPacketHandler handler = new PlayerActivityPacketHandler(logger, connection, extensionApi);
            connection.getPacketHandlers().add(handler);
            connection.getC2P().closeFuture().addListener(future -> handler.onDisconnect());
        }

    }

}
