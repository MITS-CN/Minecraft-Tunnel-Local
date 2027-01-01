package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.packet.PacketDirection;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.ProtocolState;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.AttributeKey;
import net.raphimc.netminecraft.constants.ConnectionState;
import net.raphimc.netminecraft.constants.MCPackets;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.netminecraft.packet.registry.PacketRegistry;

import java.util.Objects;
import java.util.UUID;

/** Converts NetMinecraft packets into transport-neutral PlayerKernel envelopes. */
public final class ViaProxyPacketEnvelopeFactory {
    private ViaProxyPacketEnvelopeFactory() {
    }

    public static PacketEnvelope<Packet> create(
            final UUID sessionId,
            final PacketDirection direction,
            final io.netty.channel.Channel channel,
            final Packet packet
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(packet, "packet");

        final PacketRegistry registry = Objects.requireNonNull(
                channel.attr(net.raphimc.netminecraft.constants.MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).get(),
                "channel packet registry is not initialized"
        );
        final ConnectionState connectionState = registry.getConnectionState();
        final int protocolVersion = registry.getProtocolVersion();
        final int packetId = registry.getPacketId(packet);
        final net.raphimc.netminecraft.constants.PacketDirection viaDirection =
                direction == PacketDirection.CLIENTBOUND
                        ? net.raphimc.netminecraft.constants.PacketDirection.CLIENTBOUND
                        : net.raphimc.netminecraft.constants.PacketDirection.SERVERBOUND;
        final MCPackets mappedType = MCPackets.getPacket(
                connectionState, viaDirection, protocolVersion, packetId
        );

        final ByteBuf payload = Unpooled.buffer();
        try {
            packet.write(payload, protocolVersion);
            final byte[] bytes = new byte[payload.readableBytes()];
            payload.getBytes(payload.readerIndex(), bytes);
            return new PacketEnvelope<>(
                    sessionId,
                    direction,
                    ProtocolState.valueOf(connectionState.name()),
                    protocolVersion,
                    packetId,
                    mappedType == null ? null : mappedType.name(),
                    packet,
                    bytes
            );
        } finally {
            payload.release();
        }
    }
}
