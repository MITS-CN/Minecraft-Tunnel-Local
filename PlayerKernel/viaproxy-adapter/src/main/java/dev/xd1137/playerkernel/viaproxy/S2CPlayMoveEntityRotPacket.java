package dev.xd1137.playerkernel.viaproxy;

import io.netty.buffer.ByteBuf;
import net.raphimc.netminecraft.packet.Packet;

/** Read/write decoder for protocol 777's clientbound S2C_MOVE_ENTITY_ROT packet. */
public final class S2CPlayMoveEntityRotPacket implements Packet {
    private int entityId;
    private boolean onGround;
    private byte yaw;
    private byte pitch;

    public S2CPlayMoveEntityRotPacket() {
    }

    public S2CPlayMoveEntityRotPacket(final int entityId, final boolean onGround, final byte yaw, final byte pitch) {
        if (entityId < 0) throw new IllegalArgumentException("entityId must not be negative");
        this.entityId = entityId;
        this.onGround = onGround;
        this.yaw = yaw;
        this.pitch = pitch;
    }

    @Override
    public void read(final ByteBuf in, final int protocolVersion) {
        requireProtocol777(protocolVersion);
        this.entityId = readVarInt(in);
        if (this.entityId < 0) throw new IllegalArgumentException("entityId must not be negative");
        this.onGround = in.readBoolean();
        this.yaw = in.readByte();
        this.pitch = in.readByte();
        requireFullyRead(in);
    }

    @Override
    public void write(final ByteBuf out, final int protocolVersion) {
        requireProtocol777(protocolVersion);
        if (this.entityId < 0) throw new IllegalStateException("entityId must not be negative");
        writeVarInt(out, this.entityId);
        out.writeBoolean(this.onGround);
        out.writeByte(this.yaw);
        out.writeByte(this.pitch);
    }

    public int entityId() { return this.entityId; }
    public boolean onGround() { return this.onGround; }
    /** Raw protocol Angle byte, preserved without rounding. */
    public byte yaw() { return this.yaw; }
    /** Raw protocol Angle byte, preserved without rounding. */
    public byte pitch() { return this.pitch; }
    public float yawDegrees() { return Byte.toUnsignedInt(this.yaw) * (360.0F / 256.0F); }
    public float pitchDegrees() { return Byte.toUnsignedInt(this.pitch) * (360.0F / 256.0F); }

    static void requireProtocol777(final int protocolVersion) {
        if (protocolVersion != 777) {
            throw new IllegalArgumentException("decoder only supports protocol 777, got " + protocolVersion);
        }
    }

    static int readVarInt(final ByteBuf in) {
        int result = 0;
        int position = 0;
        while (position < 35) {
            if (!in.isReadable()) throw new IllegalArgumentException("truncated VarInt");
            final byte current = in.readByte();
            result |= (current & 0x7F) << position;
            if ((current & 0x80) == 0) return result;
            position += 7;
        }
        throw new IllegalArgumentException("VarInt is too big");
    }

    static void writeVarInt(final ByteBuf out, int value) {
        do {
            int part = value & 0x7F;
            value >>>= 7;
            if (value != 0) part |= 0x80;
            out.writeByte(part);
        } while (value != 0);
    }

    static void requireFullyRead(final ByteBuf in) {
        if (in.isReadable()) {
            throw new IllegalArgumentException("packet decoder left " + in.readableBytes() + " unread bytes");
        }
    }
}
