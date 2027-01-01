package dev.xd1137.playerkernel.viaproxy;

import io.netty.buffer.ByteBuf;
import net.raphimc.netminecraft.packet.Packet;

/**
 * Read/write decoder for protocol 777's clientbound S2C_FORGET_LEVEL_CHUNK packet.
 * The wire order is chunk Z followed by chunk X.
 */
public final class S2CPlayForgetLevelChunkPacket implements Packet {
    private int chunkX;
    private int chunkZ;

    public S2CPlayForgetLevelChunkPacket() {
    }

    public S2CPlayForgetLevelChunkPacket(final int chunkX, final int chunkZ) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    @Override
    public void read(final ByteBuf in, final int protocolVersion) {
        S2CPlayMoveEntityRotPacket.requireProtocol777(protocolVersion);
        this.chunkZ = in.readInt();
        this.chunkX = in.readInt();
        S2CPlayMoveEntityRotPacket.requireFullyRead(in);
    }

    @Override
    public void write(final ByteBuf out, final int protocolVersion) {
        S2CPlayMoveEntityRotPacket.requireProtocol777(protocolVersion);
        out.writeInt(this.chunkZ);
        out.writeInt(this.chunkX);
    }

    public int chunkX() {
        return this.chunkX;
    }

    public int chunkZ() {
        return this.chunkZ;
    }
}
