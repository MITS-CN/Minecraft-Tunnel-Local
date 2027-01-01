package dev.xd1137.playerkernel.viaproxy;

import io.netty.buffer.ByteBuf;
import net.raphimc.netminecraft.packet.Packet;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only decoder for the protocol 777 clientbound LOGIN packet (S2C_LOGIN).
 *
 * NetMinecraft 3.1.8 contains the packet ID mapping but lacks a decoder for
 * this packet. The ViaProxy adapter registers this class only in the secondary
 * backend channel's packet registry.
 */
public final class S2CLoginPlayPacket implements Packet {
    private int entityId;
    private boolean hardcore;
    private List<String> dimensionNames = List.of();
    private int maxPlayers;
    private int viewDistance;
    private int simulationDistance;
    private boolean reducedDebugInfo;
    private boolean enableRespawnScreen;
    private boolean doLimitedCrafting;
    private int dimensionType;
    private String dimensionName;
    private long hashedSeed;
    private int gameMode;
    private int previousGameMode;
    private boolean debug;
    private boolean flat;
    private String deathDimension;
    private long deathPosition;
    private int portalCooldown;
    private int seaLevel;
    private boolean onlineMode;
    private boolean enforcesSecureChat;
    private int unreadBytes;

    @Override
    public void read(final ByteBuf in, final int protocolVersion) {
        if (protocolVersion != 777) {
            throw new IllegalArgumentException(
                    "S2C_LOGIN decoder only supports protocol 777, got " + protocolVersion
            );
        }
        this.entityId = in.readInt();
        this.hardcore = in.readBoolean();

        final int dimensionCount = readVarInt(in);
        if (dimensionCount < 0 || dimensionCount > 4096) {
            throw new IllegalArgumentException("Invalid dimension count: " + dimensionCount);
        }
        final List<String> dimensions = new ArrayList<>(dimensionCount);
        for (int i = 0; i < dimensionCount; i++) {
            dimensions.add(readString(in));
        }
        this.dimensionNames = List.copyOf(dimensions);

        this.maxPlayers = readVarInt(in);
        this.viewDistance = readVarInt(in);
        this.simulationDistance = readVarInt(in);
        this.reducedDebugInfo = in.readBoolean();
        this.enableRespawnScreen = in.readBoolean();
        this.doLimitedCrafting = in.readBoolean();
        this.dimensionType = readVarInt(in);
        this.dimensionName = readString(in);
        this.hashedSeed = in.readLong();
        this.gameMode = in.readUnsignedByte();
        this.previousGameMode = in.readByte();
        this.debug = in.readBoolean();
        this.flat = in.readBoolean();
        if (in.readBoolean()) {
            this.deathDimension = readString(in);
            this.deathPosition = in.readLong();
        }
        this.portalCooldown = readVarInt(in);
        this.seaLevel = readVarInt(in);
        this.onlineMode = in.readBoolean();
        this.enforcesSecureChat = in.readBoolean();
        this.unreadBytes = in.readableBytes();
        if (this.unreadBytes != 0) {
            throw new IllegalArgumentException(
                    "S2C_LOGIN protocol 777 decoder left " + this.unreadBytes + " unread bytes"
            );
        }
    }

    @Override
    public void write(final ByteBuf out, final int protocolVersion) {
        if (protocolVersion != 777) {
            throw new IllegalArgumentException(
                    "S2C_LOGIN encoder only supports protocol 777, got " + protocolVersion
            );
        }
        out.writeInt(this.entityId);
        out.writeBoolean(this.hardcore);
        writeVarInt(out, this.dimensionNames.size());
        for (final String dimension : this.dimensionNames) {
            writeString(out, dimension);
        }
        writeVarInt(out, this.maxPlayers);
        writeVarInt(out, this.viewDistance);
        writeVarInt(out, this.simulationDistance);
        out.writeBoolean(this.reducedDebugInfo);
        out.writeBoolean(this.enableRespawnScreen);
        out.writeBoolean(this.doLimitedCrafting);
        writeVarInt(out, this.dimensionType);
        writeString(out, this.dimensionName);
        out.writeLong(this.hashedSeed);
        out.writeByte(this.gameMode);
        out.writeByte(this.previousGameMode);
        out.writeBoolean(this.debug);
        out.writeBoolean(this.flat);
        out.writeBoolean(this.deathDimension != null);
        if (this.deathDimension != null) {
            writeString(out, this.deathDimension);
            out.writeLong(this.deathPosition);
        }
        writeVarInt(out, this.portalCooldown);
        writeVarInt(out, this.seaLevel);
        out.writeBoolean(this.onlineMode);
        out.writeBoolean(this.enforcesSecureChat);
    }

    public int entityId() {
        return this.entityId;
    }

    public boolean hardcore() {
        return this.hardcore;
    }

    public List<String> dimensionNames() {
        return this.dimensionNames;
    }

    public String dimensionName() {
        return this.dimensionName;
    }

    public int gameMode() {
        return this.gameMode;
    }

    public int unreadBytes() {
        return this.unreadBytes;
    }

    private static int readVarInt(final ByteBuf in) {
        int value = 0;
        int position = 0;
        byte current;
        do {
            if (position >= 35) {
                throw new IllegalArgumentException("VarInt is too big");
            }
            current = in.readByte();
            value |= (current & 0x7F) << position;
            position += 7;
        } while ((current & 0x80) != 0);
        return value;
    }

    private static void writeVarInt(final ByteBuf out, int value) {
        do {
            int part = value & 0x7F;
            value >>>= 7;
            if (value != 0) {
                part |= 0x80;
            }
            out.writeByte(part);
        } while (value != 0);
    }

    private static void writeString(final ByteBuf out, final String value) {
        final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.writeBytes(bytes);
    }

    private static String readString(final ByteBuf in) {
        final int length = readVarInt(in);
        if (length < 0 || length > in.readableBytes() || length > 32767 * 4) {
            throw new IllegalArgumentException("Invalid string byte length: " + length);
        }
        final byte[] bytes = new byte[length];
        in.readBytes(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
