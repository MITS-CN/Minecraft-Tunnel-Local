package dev.xd1137.playerkernel.packet;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable metadata and payload for one packet observed by a PlayerKernel session.
 *
 * @param <P> implementation-specific decoded packet type
 */
public final class PacketEnvelope<P> {
    private final UUID sessionId;
    private final PacketDirection direction;
    private final ProtocolState protocolState;
    private final int protocolVersion;
    private final int packetId;
    private final String packetType;
    private final P decodedPacket;
    private final byte[] payload;

    public PacketEnvelope(
            final UUID sessionId,
            final PacketDirection direction,
            final ProtocolState protocolState,
            final int protocolVersion,
            final int packetId,
            final String packetType,
            final P decodedPacket,
            final byte[] payload
    ) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.direction = Objects.requireNonNull(direction, "direction");
        this.protocolState = Objects.requireNonNull(protocolState, "protocolState");
        if (protocolVersion < 0) {
            throw new IllegalArgumentException("protocolVersion must not be negative");
        }
        if (packetId < 0) {
            throw new IllegalArgumentException("packetId must not be negative");
        }
        this.protocolVersion = protocolVersion;
        this.packetId = packetId;
        this.packetType = packetType;
        this.decodedPacket = decodedPacket;
        this.payload = Objects.requireNonNull(payload, "payload").clone();
    }

    public UUID sessionId() {
        return this.sessionId;
    }

    public PacketDirection direction() {
        return this.direction;
    }

    public ProtocolState protocolState() {
        return this.protocolState;
    }

    public int protocolVersion() {
        return this.protocolVersion;
    }

    public int packetId() {
        return this.packetId;
    }

    /** Semantic packet name when the protocol mapping is known. */
    public Optional<String> packetType() {
        return Optional.ofNullable(this.packetType);
    }

    /** Decoded implementation packet, absent when only raw packet data is available. */
    public Optional<P> decodedPacket() {
        return Optional.ofNullable(this.decodedPacket);
    }

    /** Complete packet payload excluding the packet-length and packet-ID framing. */
    public byte[] payload() {
        return this.payload.clone();
    }

    public boolean isDecoded() {
        return this.decodedPacket != null;
    }
}
