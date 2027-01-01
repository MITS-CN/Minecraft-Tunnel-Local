package dev.xd1137.playerkernel.viaproxy.command.runtime;

import dev.xd1137.playerkernel.viaproxy.command.CommandAPI;
import dev.xd1137.playerkernel.viaproxy.command.CommandDispatchResult;
import dev.xd1137.playerkernel.viaproxy.command.CommandSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import net.raphimc.netminecraft.constants.ConnectionState;
import net.raphimc.netminecraft.constants.MCPackets;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.netminecraft.packet.PacketTypes;
import net.raphimc.netminecraft.packet.UnknownPacket;
import net.raphimc.viaproxy.proxy.packethandler.PacketHandler;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.net.SocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Bridges client command and completion packets to the shared command API.
 * Unknown commands are always left for the backend to handle.
 */
final class CommandTreePacketHandler extends PacketHandler {
    private static final int BRIGADIER_MIN_PROTOCOL = 393;
    private static final boolean DEBUG = Boolean.getBoolean("playerkernel.commands.debug");

    private static void debug(String message) {
        if (DEBUG) System.err.println("[PlayerKernel][Commands][DEBUG] " + message);
    }

    CommandTreePacketHandler(ProxyConnection proxyConnection) {
        super(proxyConnection);
    }

    @Override
    public boolean handleP2S(Packet packet, List<ChannelFutureListener> listeners) {
        refreshBackendSession();
        if (this.proxyConnection.getP2sConnectionState() != ConnectionState.PLAY
                || !(packet instanceof UnknownPacket unknownPacket)) {
            return true;
        }

        // handleP2S runs after ViaProxy's inbound ViaCodec translation.
        // The packet ID and payload therefore use the client-facing protocol,
        // not the backend server protocol.
        if (this.proxyConnection.getClientVersion() == null) return true;
        int protocolVersion = this.proxyConnection.getClientVersion().getVersion();
        int commandsPacketId = MCPackets.S2C_COMMANDS.getId(protocolVersion);
        if (commandsPacketId < 0 || unknownPacket.packetId != commandsPacketId) return true;

        debug("S2C Declare Commands received: protocol=" + protocolVersion
                + ", packetId=" + unknownPacket.packetId
                + ", payloadBytes=" + (unknownPacket.data == null ? -1 : unknownPacket.data.length));

        try {
            var api = CommandAPI.get();
            var registered = api.commands().commands();
            debug("Registered command roots=" + registered.size() + " "
                    + registered.stream().map(command -> command.root().name()).toList());
            if (registered.isEmpty()) return true;

            CommandSession playerSession = session();
            var pluginTrees = registered.stream()
                    .filter(command -> api.hasPermission(playerSession, command.root().permission()))
                    .map(command -> dev.xd1137.playerkernel.viaproxy.command.brigadier.BrigadierCommandTreeFactory
                            .create(command, protocolVersion))
                    .toList();
            debug("Permission-visible plugin command trees=" + pluginTrees.size()
                    + ", sessionPresent=" + (playerSession != null));
            if (pluginTrees.isEmpty()) return true;
            int originalPayloadBytes = unknownPacket.data == null ? -1 : unknownPacket.data.length;
            var merged = dev.xd1137.playerkernel.viaproxy.command.brigadier.BrigadierCommandPacketCodec
                    .merge(unknownPacket.data, pluginTrees, protocolVersion);
            if (merged.isPresent()) {
                unknownPacket.data = merged.get();
                debug("Declare Commands merged successfully: originalBytes="
                        + originalPayloadBytes + ", mergedBytes=" + merged.get().length);
            } else {
                debug("Declare Commands merge skipped; original backend packet will be preserved.");
            }
        } catch (RuntimeException exception) {
            // Keep the original backend payload on every unsupported or invalid case.
            System.err.println("[PlayerKernel][Commands] Could not inject command tree: "
                    + exception.getMessage());
            if (DEBUG) exception.printStackTrace(System.err);
        }
        return true;
    }

    @Override
    public boolean handleC2P(Packet packet, List<ChannelFutureListener> listeners) {
        if (this.proxyConnection.getC2pConnectionState() != ConnectionState.PLAY
                || !(packet instanceof UnknownPacket unknownPacket)
                || this.proxyConnection.getClientVersion() == null) {
            return true;
        }

        int protocolVersion = this.proxyConnection.getClientVersion().getVersion();
        if (handleCommandPacket(unknownPacket, protocolVersion)) return false;
        if (handleSuggestionPacket(unknownPacket, protocolVersion)) return false;
        return true;
    }

    private boolean handleCommandPacket(UnknownPacket packet, int protocolVersion) {
        int commandPacketId = MCPackets.C2S_CHAT_COMMAND.getId(protocolVersion);
        boolean modernCommandPacket = commandPacketId >= 0 && packet.packetId == commandPacketId;
        boolean legacyChatPacket = protocolVersion < 759
                && packet.packetId == MCPackets.C2S_CHAT.getId(protocolVersion);
        if (!modernCommandPacket && !legacyChatPacket) return false;

        try {
            ByteBuf input = Unpooled.wrappedBuffer(packet.data);
            String message = PacketTypes.readString(input, 256);
            String commandLine;
            if (modernCommandPacket) {
                commandLine = "/" + message;
            } else {
                if (!message.startsWith("/")) return false;
                commandLine = message;
            }

            if (!isRegisteredRoot(commandLine)) return false;
            CommandSession session = session();
            if (session == null) return false;

            String commandRoot = commandLine.substring(1).split("\\s+", 2)[0];
            debug("C2S command received: root=/" + commandRoot
                    + ", characters=" + commandLine.length());
            CommandDispatchResult result = CommandAPI.get().dispatcher().dispatch(session, commandLine);
            debug("C2S command dispatch result: root=/" + commandRoot + ", result=" + result);
            if (result == CommandDispatchResult.UNKNOWN_COMMAND
                    || result == CommandDispatchResult.INCOMPLETE
                    || result == CommandDispatchResult.INVALID_ARGUMENT
                    || result == CommandDispatchResult.NO_EXECUTOR) {
                // A root may intentionally expose a subcommand for another
                // packet handler/plugin. Leave unhandled branches in the chain.
                return false;
            }
            if (result != CommandDispatchResult.EXECUTED) {
                System.err.println("[PlayerKernel][Commands] Command " + commandLine
                        + " was not executed: " + result);
            }
            // Consume plugin-owned branches, including permission and execution failures.
            return true;
        } catch (RuntimeException exception) {
            // Malformed packet: leave it untouched for ViaProxy/backend handling.
            return false;
        }
    }

    private boolean handleSuggestionPacket(UnknownPacket packet, int protocolVersion) {
        if (protocolVersion < BRIGADIER_MIN_PROTOCOL
                || packet.packetId != MCPackets.C2S_COMMAND_SUGGESTION.getId(protocolVersion)) {
            return false;
        }

        try {
            ByteBuf input = Unpooled.wrappedBuffer(packet.data);
            int transactionId = PacketTypes.readVarInt(input);
            String text = PacketTypes.readString(input, 32_500);
            if (!text.startsWith("/")) return false;
            if (!matchesRegisteredRootPrefix(text)) return false;

            CommandSession session = session();
            if (session == null) return false;
            List<String> matches = CommandAPI.get().dispatcher().suggest(session, text);
            debug("C2S completion: input=" + text + ", matches=" + matches.size());

            int responsePacketId = MCPackets.S2C_COMMAND_SUGGESTIONS.getId(protocolVersion);
            if (responsePacketId < 0) return false;

            int start = Math.min(text.length(), text.lastIndexOf(' ') + 1);
            ByteBuf response = Unpooled.buffer();
            PacketTypes.writeVarInt(response, transactionId);
            PacketTypes.writeVarInt(response, start);
            PacketTypes.writeVarInt(response, text.length() - start);
            PacketTypes.writeVarInt(response, matches.size());
            for (String match : matches) {
                PacketTypes.writeString(response, match);
                response.writeBoolean(false); // No tooltip component.
            }

            this.proxyConnection.getC2P().writeAndFlush(
                    new UnknownPacket(responsePacketId, ByteBufUtil.getBytes(response)))
                    .addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
            return true;
        } catch (RuntimeException exception) {
            // Do not consume requests we could not safely parse or answer.
            return false;
        }
    }

    private boolean isRegisteredRoot(String input) {
        String commandLine = input.startsWith("/") ? input.substring(1) : input;
        int separator = commandLine.indexOf(' ');
        String root = separator < 0 ? commandLine : commandLine.substring(0, separator);
        return !root.isEmpty() && CommandAPI.get().commands().find(root).isPresent();
    }

    private boolean matchesRegisteredRootPrefix(String input) {
        String commandLine = input.substring(1);
        int separator = commandLine.indexOf(' ');
        String rootPrefix = separator < 0 ? commandLine : commandLine.substring(0, separator);
        return CommandAPI.get().commands().commands().stream()
                .anyMatch(command -> command.root().name().startsWith(rootPrefix));
    }

    private void refreshBackendSession() {
        SocketAddress address = this.proxyConnection.getServerAddress();
        if (address == null || this.proxyConnection.getGameProfile() == null
                || this.proxyConnection.getGameProfile().id() == null) {
            return;
        }

        UUID playerId = this.proxyConnection.getGameProfile().id();
        var api = CommandAPI.get();
        api.sessions().find(playerId).ifPresent(current -> {
            String resolved = api.resolveBackendServer(address);
            if (!Objects.equals(current.backendServer(), resolved)) {
                api.sessions().updateBackendServer(playerId, resolved);
            }
        });
    }

    private CommandSession session() {
        if (this.proxyConnection.getGameProfile() == null
                || this.proxyConnection.getGameProfile().id() == null
                || this.proxyConnection.getClientVersion() == null) {
            return null;
        }

        UUID playerId = this.proxyConnection.getGameProfile().id();
        String username = this.proxyConnection.getGameProfile().name();
        if (username == null || username.isBlank()) return null;
        return CommandAPI.get().sessions().find(playerId).orElseGet(() ->
                new CommandSession(
                        playerId,
                        username,
                        this.proxyConnection,
                        null,
                        this.proxyConnection.getClientVersion().getVersion(),
                        System.currentTimeMillis()
                ));
    }
}
