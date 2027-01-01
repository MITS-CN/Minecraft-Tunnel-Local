package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.ProtocolState;
import net.raphimc.netminecraft.packet.Packet;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;

/**
 * Small dependency-free logger for the ViaProxy adapter.
 *
 * Every line uses the same columns so session and routing diagnostics remain
 * readable when mixed with ViaProxy's own output.
 */
final class PlayerKernelLog {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Path PACKET_TRACE_CONFIG =
            Path.of("plugins", "NekoGate", "config.properties");
    private static final boolean TRACE_PACKETS = readPacketTraceSetting(PACKET_TRACE_CONFIG);

    private PlayerKernelLog() {
    }

    static boolean packetTraceEnabled() {
        return TRACE_PACKETS;
    }

    static boolean readPacketTraceSetting(final Path configFile) {
        if (!Files.isRegularFile(configFile)) {
            return false;
        }

        final Properties config = new Properties();
        try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            config.load(reader);
            return Boolean.parseBoolean(config.getProperty("debug.packet_trace", "false").trim());
        } catch (IOException | IllegalArgumentException error) {
            return false;
        }
    }

    static void session(
            final UUID sessionId,
            final String playerName,
            final String event,
            final String detail
    ) {
        write("SESSION", sessionId, playerName, event, detail);
    }

    static void route(
            final UUID sessionId,
            final String playerName,
            final String event,
            final String detail
    ) {
        write("ROUTE", sessionId, playerName, event, detail);
    }

    static void lifecycle(
            final UUID sessionId,
            final String playerName,
            final String event,
            final String detail
    ) {
        write("LIFECYCLE", sessionId, playerName, event, detail);
    }

    static void plugin(final String event, final String detail) {
        write("PLUGIN", null, "-", event, detail);
    }

    /**
     * Logs inbound PLAY packets only when the opt-in packet trace is enabled.
     * Payload bytes are never dumped; protocol-777 rotation and chunk-unload
     * decoders expose selected semantic fields for focused integration diagnostics.
     */
    static void inboundPacket(final PacketEnvelope<Packet> envelope, final String playerName) {
        if (!TRACE_PACKETS || envelope.protocolState() != ProtocolState.PLAY) {
            return;
        }

        final Packet packet = envelope.decodedPacket().orElse(null);
        final String packetType = envelope.packetType().orElse("UNKNOWN");
        final StringBuilder detail = new StringBuilder()
                .append("direction=").append(envelope.direction())
                .append(" state=").append(envelope.protocolState())
                .append(" protocol=").append(envelope.protocolVersion())
                .append(" packetId=0x").append(String.format(Locale.ROOT, "%02X", envelope.packetId()))
                .append(" type=").append(packetType)
                .append(" decoded=").append(packet == null ? "false" : packet.getClass().getSimpleName())
                .append(" payloadBytes=").append(envelope.payload().length);

        if (packet instanceof S2CPlayMoveEntityRotPacket rotation) {
            detail.append(" entityId=").append(rotation.entityId())
                    .append(" onGround=").append(rotation.onGround())
                    .append(" yawRaw=").append(Byte.toUnsignedInt(rotation.yaw()))
                    .append(" pitchRaw=").append(Byte.toUnsignedInt(rotation.pitch()))
                    .append(" yawDegrees=").append(String.format(Locale.ROOT, "%.3f", rotation.yawDegrees()))
                    .append(" pitchDegrees=").append(String.format(Locale.ROOT, "%.3f", rotation.pitchDegrees()));
        } else if (packet instanceof S2CPlayRotateHeadPacket headRotation) {
            detail.append(" entityId=").append(headRotation.entityId())
                    .append(" headYawRaw=").append(Byte.toUnsignedInt(headRotation.headYaw()))
                    .append(" headYawDegrees=")
                    .append(String.format(Locale.ROOT, "%.3f", headRotation.headYawDegrees()));
        } else if (packet instanceof S2CPlayForgetLevelChunkPacket unload) {
            detail.append(" chunkX=").append(unload.chunkX())
                    .append(" chunkZ=").append(unload.chunkZ());
        }

        write("PACKET", envelope.sessionId(), playerName, "INBOUND", detail.toString());
    }

    private static void write(
            final String category,
            final UUID sessionId,
            final String playerName,
            final String event,
            final String detail
    ) {
        final String id = sessionId == null ? "-" : sessionId.toString();
        final String safeName = playerName == null ? "-" : playerName;
        System.out.printf(
                Locale.ROOT,
                "%s [PlayerKernel] %-9s session=%-36s player=%-16s event=%-18s %s%n",
                LocalTime.now().format(TIME),
                category,
                id,
                safeName,
                event,
                detail == null ? "" : detail
        );
    }
}
