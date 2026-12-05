package cn.mits.nekogate;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.raphimc.netminecraft.packet.PacketTypes;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Appends proxy-owned Brigadier nodes to the backend command graph.
 *
 * Minecraft's Brigadier dispatcher serializes its root node at index zero.
 * All backend nodes after that are treated as opaque bytes so new vanilla or
 * modded parser types remain compatible across protocol versions.
 */
final class BrigadierCommandTree {
    private static final int MAX_NODE_COUNT = 100_000;
    // In the 1.19+ command_argument_type registry, brigadier:string is id 5.
    private static final int BRIGADIER_STRING_ARGUMENT_ID = 5;

    private BrigadierCommandTree() { }

    static byte[] appendCommands(byte[] packetData, Map<String, List<String>> commands) {
        if (packetData == null || packetData.length < 4 || commands == null || commands.isEmpty()) {
            return packetData;
        }

        Map<String, List<String>> safeCommands = new TreeMap<>();
        commands.forEach((name, children) -> {
            if (name == null || !name.matches("[a-z0-9_-]{1,32}")) return;
            List<String> safeChildren = (children == null ? List.<String>of() : children).stream()
                    .filter(child -> child != null && child.matches("[a-z0-9_-]{1,32}"))
                    .distinct()
                    .sorted()
                    .toList();
            safeCommands.put(name, safeChildren);
        });
        if (safeCommands.isEmpty()) return packetData;

        List<String> authCommands = safeCommands.getOrDefault("ng", List.of()).stream()
                .filter(BrigadierCommandTree::hasAuthenticationArguments)
                .toList();
        int literalChildren = safeCommands.values().stream().mapToInt(List::size).sum();
        int argumentNodes = authCommands.stream().mapToInt(BrigadierCommandTree::argumentCount).sum();
        int addedNodes = safeCommands.size() + literalChildren + argumentNodes;

        ByteBuf input = Unpooled.wrappedBuffer(packetData);
        ByteBuf output = Unpooled.buffer(packetData.length + addedNodes * 48 + 16);
        try {
            int nodeCount = PacketTypes.readVarInt(input);
            if (nodeCount < 1 || nodeCount > MAX_NODE_COUNT
                    || addedNodes > MAX_NODE_COUNT - nodeCount) {
                return packetData;
            }

            // The packet ends with a VarInt root index. Brigadier's root is
            // serialized first, so its index is exactly zero (one byte).
            int rootIndexOffset = packetData.length - 1;
            if (rootIndexOffset <= input.readerIndex() || packetData[rootIndexOffset] != 0) {
                return packetData;
            }

            int rootFlags = input.readUnsignedByte();
            if ((rootFlags & 0x03) != 0 || (rootFlags & 0x08) != 0 || (rootFlags & 0x10) != 0) {
                return packetData;
            }

            int originalChildCount = PacketTypes.readVarInt(input);
            if (originalChildCount < 0 || originalChildCount > nodeCount
                    || originalChildCount > MAX_NODE_COUNT - safeCommands.size()) {
                return packetData;
            }

            int childrenStart = input.readerIndex();
            for (int i = 0; i < originalChildCount; i++) {
                int childIndex = PacketTypes.readVarInt(input);
                if (childIndex < 0 || childIndex >= nodeCount) return packetData;
            }
            int rootNodeEnd = input.readerIndex();
            if (rootNodeEnd > rootIndexOffset) return packetData;

            int firstLiteralChild = nodeCount + safeCommands.size();
            int firstArgumentNode = firstLiteralChild + literalChildren;
            Map<String, Integer> authArgumentStarts = new java.util.LinkedHashMap<>();
            int nextArgumentNode = firstArgumentNode;
            for (String command : authCommands) {
                authArgumentStarts.put(command, nextArgumentNode);
                nextArgumentNode += argumentCount(command);
            }

            PacketTypes.writeVarInt(output, nodeCount + addedNodes);
            output.writeByte(rootFlags);
            PacketTypes.writeVarInt(output, originalChildCount + safeCommands.size());
            output.writeBytes(packetData, childrenStart, rootNodeEnd - childrenStart);

            for (int i = 0; i < safeCommands.size(); i++) {
                PacketTypes.writeVarInt(output, nodeCount + i);
            }

            // Keep every backend node byte-for-byte intact. This deliberately
            // avoids decoding parser registries that change between releases.
            output.writeBytes(packetData, rootNodeEnd, rootIndexOffset - rootNodeEnd);

            int nextLiteralChild = firstLiteralChild;
            for (Map.Entry<String, List<String>> command : safeCommands.entrySet()) {
                List<String> children = command.getValue();
                output.writeByte(0x05); // executable literal command
                PacketTypes.writeVarInt(output, children.size());
                for (int i = 0; i < children.size(); i++) {
                    PacketTypes.writeVarInt(output, nextLiteralChild++);
                }
                PacketTypes.writeString(output, command.getKey());
            }

            for (Map.Entry<String, List<String>> command : safeCommands.entrySet()) {
                for (String child : command.getValue()) {
                    Integer argumentStart = command.getKey().equals("ng")
                            ? authArgumentStarts.get(child) : null;
                    if (argumentStart != null) {
                        output.writeByte(0x01); // literal with an argument child
                        PacketTypes.writeVarInt(output, 1);
                        PacketTypes.writeVarInt(output, argumentStart);
                    } else {
                        output.writeByte(0x05); // executable literal subcommand
                        PacketTypes.writeVarInt(output, 0);
                    }
                    PacketTypes.writeString(output, child);
                }
            }

            // /ng login <account> <password>
            // /ng register <account> <password> <confirm-password>
            // /ng changepassword <old-password> <new-password>
            for (String command : authCommands) {
                int nodeIndex = authArgumentStarts.get(command);
                String[] arguments = argumentsFor(command);
                for (int i = 0; i < arguments.length; i++) {
                    boolean terminal = i == arguments.length - 1;
                    output.writeByte(terminal ? 0x06 : 0x02);
                    PacketTypes.writeVarInt(output, terminal ? 0 : 1);
                    if (!terminal) {
                        // nodeIndex already points at this argument node. Link it to
                        // the immediately following argument node exactly once.
                        PacketTypes.writeVarInt(output, nodeIndex + 1);
                    }
                    PacketTypes.writeString(output, arguments[i]);

                    // Parser is a numeric registry VarInt, NOT "brigadier:string".
                    PacketTypes.writeVarInt(output, BRIGADIER_STRING_ARGUMENT_ID);
                    PacketTypes.writeVarInt(output, arguments[i].equals("account") ? 0 : 1);
                    nodeIndex++;
                }
            }

            PacketTypes.writeVarInt(output, 0); // root node index
            byte[] rewritten = new byte[output.readableBytes()];
            output.readBytes(rewritten);
            return rewritten;
        } catch (RuntimeException ignored) {
            // Unknown packet layouts are forwarded unchanged rather than corrupted.
            return packetData;
        } finally {
            input.release();
            output.release();
        }
    }

    private static boolean hasAuthenticationArguments(String command) {
        return command.equals("login") || command.equals("register")
                || command.equals("changepassword");
    }

    private static int argumentCount(String command) {
        return argumentsFor(command).length;
    }

    private static String[] argumentsFor(String command) {
        return switch (command) {
            case "login" -> new String[]{"account", "password"};
            case "register" -> new String[]{"account", "password", "confirm-password"};
            case "changepassword" -> new String[]{"old-password", "new-password"};
            default -> new String[0];
        };
    }
}
