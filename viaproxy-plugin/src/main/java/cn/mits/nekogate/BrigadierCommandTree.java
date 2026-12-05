package cn.mits.nekogate;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.raphimc.netminecraft.packet.PacketTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Appends proxy-owned Brigadier nodes to a backend command tree.
 *
 * The command argument parser is encoded as a numeric registry id in 1.19+.
 * In the supported 1.21.11 and 26.3 registries, brigadier:string is id 5.
 */
final class BrigadierCommandTree {
    private static final int MAX_NODE_COUNT = 100_000;
    private static final int BRIGADIER_STRING_ARGUMENT_ID = 5;

    private BrigadierCommandTree() { }

    private record NodeSlice(int start, int childrenStart, int childrenEnd, int end,
                             int flags, List<Integer> children) { }

    static byte[] appendCommands(byte[] packetData, Map<String, List<String>> commands) {
        if (packetData == null || packetData.length == 0 || commands == null || commands.isEmpty()) {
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

            List<NodeSlice> nodes = new ArrayList<>(nodeCount);
            for (int index = 0; index < nodeCount; index++) {
                int start = input.readerIndex();
                int flags = input.readUnsignedByte();
                int childCount = PacketTypes.readVarInt(input);
                if (childCount < 0 || childCount > nodeCount) return packetData;

                int childrenStart = input.readerIndex();
                List<Integer> children = new ArrayList<>(childCount);
                for (int child = 0; child < childCount; child++) {
                    int childIndex = PacketTypes.readVarInt(input);
                    if (childIndex < 0 || childIndex >= nodeCount) return packetData;
                    children.add(childIndex);
                }
                int childrenEnd = input.readerIndex();

                if ((flags & 0x08) != 0) {
                    int redirect = PacketTypes.readVarInt(input);
                    if (redirect < 0 || redirect >= nodeCount) return packetData;
                }

                int nodeType = flags & 0x03;
                if (nodeType == 1 || nodeType == 2) {
                    PacketTypes.readString(input, 32767);
                } else if (nodeType != 0) {
                    return packetData;
                }

                if (nodeType == 2) {
                    int parserId = PacketTypes.readVarInt(input);
                    if (!skipParserProperties(input, parserId)) {
                        // Unknown parser layouts must never be guessed. Forward the
                        // backend tree unchanged rather than risk corrupting the packet.
                        return packetData;
                    }
                }

                if ((flags & 0x10) != 0) {
                    PacketTypes.readString(input, 32767);
                }

                nodes.add(new NodeSlice(start, childrenStart, childrenEnd,
                        input.readerIndex(), flags, List.copyOf(children)));
            }

            int rootIndex = PacketTypes.readVarInt(input);
            if (rootIndex < 0 || rootIndex >= nodeCount || input.isReadable()) return packetData;
            NodeSlice root = nodes.get(rootIndex);
            if ((root.flags() & 0x03) != 0 || (root.flags() & 0x08) != 0
                    || (root.flags() & 0x10) != 0) {
                return packetData;
            }

            int firstLiteralChild = nodeCount + safeCommands.size();
            int firstArgumentNode = firstLiteralChild + literalChildren;
            Map<String, Integer> authArgumentStarts = new java.util.LinkedHashMap<>();
            int nextArgumentNode = firstArgumentNode;
            for (String command : authCommands) {
                authArgumentStarts.put(command, nextArgumentNode);
                nextArgumentNode += argumentCount(command);
            }

            PacketTypes.writeVarInt(output, nodeCount + addedNodes);
            for (int index = 0; index < nodes.size(); index++) {
                NodeSlice node = nodes.get(index);
                if (index != rootIndex) {
                    output.writeBytes(packetData, node.start(), node.end() - node.start());
                    continue;
                }

                output.writeByte(node.flags());
                PacketTypes.writeVarInt(output, node.children().size() + safeCommands.size());
                output.writeBytes(packetData, node.childrenStart(),
                        node.childrenEnd() - node.childrenStart());
                for (int i = 0; i < safeCommands.size(); i++) {
                    PacketTypes.writeVarInt(output, nodeCount + i);
                }
                output.writeBytes(packetData, node.childrenEnd(), node.end() - node.childrenEnd());
            }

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
                    if (!terminal) PacketTypes.writeVarInt(output, nodeIndex + i + 1);
                    PacketTypes.writeString(output, arguments[i]);

                    // IMPORTANT: since 1.19 the parser is a registry VarInt, not
                    // an identifier string. "brigadier:string" is registry id 5.
                    PacketTypes.writeVarInt(output, BRIGADIER_STRING_ARGUMENT_ID);
                    PacketTypes.writeVarInt(output, arguments[i].equals("account") ? 0 : 1);
                    nodeIndex++;
                }
            }

            PacketTypes.writeVarInt(output, rootIndex);
            byte[] rewritten = new byte[output.readableBytes()];
            output.readBytes(rewritten);
            return rewritten;
        } catch (RuntimeException ignored) {
            return packetData;
        } finally {
            input.release();
            output.release();
        }
    }

    /**
     * Skips the network properties for known vanilla command argument parser ids.
     * The ids below match the 1.21.11 and 26.3 command-argument registries.
     * Unknown ids fail closed: the original packet is forwarded unchanged.
     */
    private static boolean skipParserProperties(ByteBuf input, int parserId) {
        switch (parserId) {
            case 0, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
                    21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 32, 33, 34, 35,
                    36, 37, 38, 39, 40, 41, 42, 49, 50, 51, 52, 53, 54, 55, 56,
                    // 26.3 adds these singleton argument types without wire properties.
                    57, 58, 59, 60, 61, 62:
                return true;
            case 1:
                skipFloatBounds(input);
                return true;
            case 2:
                skipDoubleBounds(input);
                return true;
            case 3:
                skipIntBounds(input);
                return true;
            case 4:
                skipLongBounds(input);
                return true;
            case 5:
                PacketTypes.readVarInt(input);
                return true;
            case 6, 31:
                input.readByte();
                return true;
            case 43:
                input.readInt();
                return true;
            case 44, 45, 46, 47, 48:
                PacketTypes.readString(input, 32767);
                return true;
            default:
                return false;
        }
    }

    private static int readBoundFlags(ByteBuf input) {
        return input.readUnsignedByte();
    }

    private static void skipFloatBounds(ByteBuf input) {
        int flags = readBoundFlags(input);
        if ((flags & 0x01) != 0) input.readFloat();
        if ((flags & 0x02) != 0) input.readFloat();
    }

    private static void skipDoubleBounds(ByteBuf input) {
        int flags = readBoundFlags(input);
        if ((flags & 0x01) != 0) input.readDouble();
        if ((flags & 0x02) != 0) input.readDouble();
    }

    private static void skipIntBounds(ByteBuf input) {
        int flags = readBoundFlags(input);
        if ((flags & 0x01) != 0) input.readInt();
        if ((flags & 0x02) != 0) input.readInt();
    }

    private static void skipLongBounds(ByteBuf input) {
        int flags = readBoundFlags(input);
        if ((flags & 0x01) != 0) input.readLong();
        if ((flags & 0x02) != 0) input.readLong();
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
