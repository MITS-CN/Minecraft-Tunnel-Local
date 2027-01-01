package dev.xd1137.playerkernel.viaproxy;

import io.netty.buffer.ByteBuf;
import net.raphimc.netminecraft.packet.Packet;

/** Read/write decoder for protocol 777's clientbound S2C_ROTATE_HEAD packet. */
public final class S2CPlayRotateHeadPacket implements Packet {
    private int entityId;
    private byte headYaw;

    public S2CPlayRotateHeadPacket() {
    }

    public S2CPlayRotateHeadPacket(final int entityId, final byte headYaw) {
        if (entityId < 0) throw new IllegalArgumentException("entityId must not be negative");
        this.entityId = entityId;
        this.headYaw = headYaw;
    }

    @Override
    public void read(final ByteBuf in, final int protocolVersion) {
        S2CPlayMoveEntityRotPacket.requireProtocol777(protocolVersion);
        this.entityId = S2CPlayMoveEntityRotPacket.readVarInt(in);
        if (this.entityId < 0) throw new IllegalArgumentException("entityId must not be negative");
        this.headYaw = in.readByte();
        S2CPlayMoveEntityRotPacket.requireFullyRead(in);
    }

    @Override
    public void write(final ByteBuf out, final int protocolVersion) {
        S2CPlayMoveEntityRotPacket.requireProtocol777(protocolVersion);
        if (this.entityId < 0) throw new IllegalStateException("entityId must not be negative");
        S2CPlayMoveEntityRotPacket.writeVarInt(out, this.entityId);
        out.writeByte(this.headYaw);
    }

    public int entityId() { return this.entityId; }
    /** Raw protocol Angle byte, preserved without rounding. */
    public byte headYaw() { return this.headYaw; }
    public float headYawDegrees() { return Byte.toUnsignedInt(this.headYaw) * (360.0F / 256.0F); }
}
