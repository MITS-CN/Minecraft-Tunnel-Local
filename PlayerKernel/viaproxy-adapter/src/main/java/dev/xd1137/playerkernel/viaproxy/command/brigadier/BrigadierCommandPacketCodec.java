package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Strict codec for the Java Play clientbound Declare Commands payload.
 *
 * <p>Only parser property layouts explicitly listed here are decoded. If a
 * backend uses another parser, malformed data, or trailing bytes, decode
 * returns {@link Optional#empty()} so callers can forward the original packet
 * unchanged. This conservative behavior is intentional: parser properties
 * are not length-prefixed in the protocol.</p>
 */
public final class BrigadierCommandPacketCodec {
    private static final int MAX_NODES = 32_767;
    private static final int MAX_STRING_BYTES = 32_767;
    /** Protocol 759 is Java 1.19, where command argument parsers became registry VarInts. */
    private static final int NUMERIC_PARSER_ID_PROTOCOL = 759;
    private static final boolean DEBUG = Boolean.getBoolean("playerkernel.commands.debug");

    private static void debug(String message) {
        if (DEBUG) System.err.println("[PlayerKernel][Commands][DEBUG] " + message);
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) return "null";
        StringBuilder result = new StringBuilder(Math.min(bytes.length, 256) * 3);
        int length = Math.min(bytes.length, 256);
        for (int i = 0; i < length; i++) {
            if (i > 0) result.append(' ');
            result.append(String.format("%02x", bytes[i] & 0xff));
        }
        if (bytes.length > length) result.append(" ... (").append(bytes.length).append(" bytes total)");
        return result.toString();
    }

    private BrigadierCommandPacketCodec() {
    }

    private static void decodeFailure(byte[] payload, int protocolVersion,
                                      String reason, int nodeIndex, int offset) {
        int payloadBytes = payload == null ? -1 : payload.length;
        String context = payload == null ? "null" : hexWindow(payload, offset);
        debug("Backend command tree decode failed: reason=" + reason
                + ", nodeIndex=" + nodeIndex + ", offset=" + offset
                + ", protocol=" + protocolVersion + ", payloadBytes=" + payloadBytes
                + ", contextHex=" + context);
    }

    /** Returns a bounded byte window around the failing decoder offset. */
    private static String hexWindow(byte[] bytes, int offset) {
        if (bytes == null) return "null";
        int safeOffset = Math.max(0, Math.min(offset, bytes.length));
        int start = Math.max(0, safeOffset - 12);
        int end = Math.min(bytes.length, safeOffset + 20);
        StringBuilder result = new StringBuilder((end - start) * 3);
        for (int i = start; i < end; i++) {
            if (i > start) result.append(' ');
            result.append(String.format("%02x", bytes[i] & 0xff));
        }
        return "[" + start + ".." + end + "] " + result;
    }

    public static Optional<BrigadierCommandTree> decode(byte[] payload, int protocolVersion) {
        if (payload == null) {
            decodeFailure(null, protocolVersion, "null payload", -1, 0);
            return Optional.empty();
        }
        if (protocolVersion < BrigadierCommandTreeFactory.MIN_PROTOCOL_VERSION) {
            decodeFailure(payload, protocolVersion, "unsupported protocol version", -1, 0);
            return Optional.empty();
        }

        Reader in = new Reader(payload);
        int nodeIndex = -1;
        try {
            int count = in.readVarInt();
            if (count < 1 || count > MAX_NODES) {
                decodeFailure(payload, protocolVersion, "invalid node count=" + count,
                        -1, in.position());
                return Optional.empty();
            }

            List<BrigadierNode> nodes = new ArrayList<>(count);
            for (nodeIndex = 0; nodeIndex < count; nodeIndex++) {
                int nodeStart = in.position();
                int flags = in.readUnsignedByte();
                // 0x20 is the vanilla "restricted" command-node flag (protocol 759+).
                // Only the upper two bits remain reserved.
                if ((flags & ~0x3f) != 0) {
                    decodeFailure(payload, protocolVersion,
                            "reserved node flag bits set: flags=0x" + Integer.toHexString(flags),
                            nodeIndex, nodeStart);
                    return Optional.empty();
                }

                int nodeType = flags & 0x03;
                if (nodeType > 2) {
                    decodeFailure(payload, protocolVersion, "invalid node type=" + nodeType,
                            nodeIndex, nodeStart);
                    return Optional.empty();
                }

                int childCount = in.readVarInt();
                if (childCount < 0 || childCount > count) {
                    decodeFailure(payload, protocolVersion, "invalid child count=" + childCount
                                    + ", nodeCount=" + count,
                            nodeIndex, in.position());
                    return Optional.empty();
                }

                List<Integer> children = new ArrayList<>(childCount);
                for (int child = 0; child < childCount; child++) {
                    int childIndex = in.readVarInt();
                    if (childIndex < 0 || childIndex >= count) {
                        decodeFailure(payload, protocolVersion, "child index out of range=" + childIndex
                                        + ", nodeCount=" + count,
                                nodeIndex, in.position());
                        return Optional.empty();
                    }
                    children.add(childIndex);
                }

                Integer redirect = (flags & 0x08) != 0 ? in.readVarInt() : null;
                if (redirect != null && (redirect < 0 || redirect >= count)) {
                    decodeFailure(payload, protocolVersion, "redirect index out of range=" + redirect
                                    + ", nodeCount=" + count,
                            nodeIndex, in.position());
                    return Optional.empty();
                }

                String name = nodeType == 0 ? null : in.readString();
                String parser = null;
                byte[] properties = new byte[0];
                String suggestions = null;
                if (nodeType == 2) {
                    int parserOffset = in.position();
                    int parserId = -1;
                    if (protocolVersion >= NUMERIC_PARSER_ID_PROTOCOL) {
                        parserId = in.readVarInt();
                        parser = parserIdentifier(parserId, protocolVersion);
                    } else {
                        parser = in.readString();
                    }
                    if (parser == null) {
                        decodeFailure(payload, protocolVersion,
                                "unsupported parserId=" + parserId,
                                nodeIndex, parserOffset);
                        return Optional.empty();
                    }

                    properties = readParserProperties(in, parser, protocolVersion);
                    if (properties == null) {
                        decodeFailure(payload, protocolVersion,
                                "unsupported parser properties for parser=" + parser
                                        + ", parserId=" + parserId,
                                nodeIndex, parserOffset);
                        return Optional.empty();
                    }
                    if ((flags & 0x10) != 0) suggestions = in.readString();
                }

                nodes.add(new BrigadierNode(
                        switch (nodeType) {
                            case 0 -> BrigadierNode.Kind.ROOT;
                            case 1 -> BrigadierNode.Kind.LITERAL;
                            default -> BrigadierNode.Kind.ARGUMENT;
                        },
                        name, children, redirect, parser, properties, suggestions,
                        (flags & 0x04) != 0, (flags & 0x20) != 0));
            }

            int rootOffset = in.position();
            int rootIndex = in.readVarInt();
            if (rootIndex < 0 || rootIndex >= nodes.size()) {
                decodeFailure(payload, protocolVersion, "root index out of range=" + rootIndex
                                + ", nodeCount=" + nodes.size(),
                        -1, rootOffset);
                return Optional.empty();
            }
            if (nodes.get(rootIndex).kind() != BrigadierNode.Kind.ROOT) {
                decodeFailure(payload, protocolVersion, "root index points to non-root node="
                                + rootIndex + ", kind=" + nodes.get(rootIndex).kind(),
                        rootIndex, rootOffset);
                return Optional.empty();
            }
            if (in.remaining() != 0) {
                decodeFailure(payload, protocolVersion, "trailing bytes=" + in.remaining(),
                        -1, in.position());
                return Optional.empty();
            }
            return Optional.of(new BrigadierCommandTree(normalizeRoot(nodes, rootIndex)));
        } catch (RuntimeException exception) {
            decodeFailure(payload, protocolVersion,
                    "exception=" + exception.getClass().getSimpleName()
                            + (exception.getMessage() == null ? "" : ": " + exception.getMessage()),
                    nodeIndex, in.position());
            return Optional.empty();
        }
    }
    /**
     * Decodes, merges, and re-encodes a backend payload. Empty means the caller
     * must forward the original payload unchanged.
     */
    public static Optional<byte[]> merge(byte[] backendPayload,
                                         List<BrigadierCommandTree> pluginTrees,
                                         int protocolVersion) {
        Optional<BrigadierCommandTree> backend = decode(backendPayload, protocolVersion);
        if (backend.isEmpty()) return Optional.empty();
        try {
            BrigadierCommandTree merged = BrigadierTreeMerger.merge(backend.get(), pluginTrees);
            byte[] encoded = encode(merged, protocolVersion);
            debug("Command tree codec merge complete: backendNodes=" + backend.get().nodes().size()
                    + ", pluginTrees=" + pluginTrees.size() + ", mergedNodes=" + merged.nodes().size()
                    + ", outputBytes=" + encoded.length);
            return Optional.of(encoded);
        } catch (IllegalArgumentException exception) {
            debug("Command tree merge/encode failed: " + exception.getMessage());
            return Optional.empty();
        }
    }

    public static byte[] encode(BrigadierCommandTree tree, int protocolVersion) {
        if (tree == null) throw new IllegalArgumentException("tree cannot be null");
        if (protocolVersion < BrigadierCommandTreeFactory.MIN_PROTOCOL_VERSION) throw new IllegalArgumentException("Unsupported protocol version: " + protocolVersion);
        Writer out = new Writer();
        out.writeVarInt(tree.nodes().size());
        for (BrigadierNode node : tree.nodes()) {
            int type = switch (node.kind()) {
                case ROOT -> 0;
                case LITERAL -> 1;
                case ARGUMENT -> 2;
            };
            int flags = type | (node.executable() ? 0x04 : 0)
                    | (node.redirect() != null ? 0x08 : 0)
                    | (node.suggestionProvider() != null ? 0x10 : 0)
                    | (node.restricted() ? 0x20 : 0);
            out.writeByte(flags);
            out.writeVarInt(node.children().size());
            for (int child : node.children()) out.writeVarInt(child);
            if (node.redirect() != null) out.writeVarInt(node.redirect());
            if (node.kind() != BrigadierNode.Kind.ROOT) out.writeString(node.name());
            if (node.kind() == BrigadierNode.Kind.ARGUMENT) {
                // Validate that the parser layout is understood before emitting it.
                if (!isSupportedParser(node.parser(), protocolVersion)) {
                    throw new IllegalArgumentException("Unsupported Brigadier parser: " + node.parser());
                }
                if (protocolVersion >= NUMERIC_PARSER_ID_PROTOCOL) {
                    int parserId = parserId(node.parser(), protocolVersion);
                    if (parserId < 0) {
                        throw new IllegalArgumentException("Unsupported Brigadier parser for protocol "
                                + protocolVersion + ": " + node.parser());
                    }
                    out.writeVarInt(parserId);
                } else {
                    out.writeString(node.parser());
                }
                out.writeBytes(node.parserProperties());
                if (node.suggestionProvider() != null) out.writeString(node.suggestionProvider());
            }
        }
        out.writeVarInt(0);
        byte[] encoded = out.toByteArray();
        if (decode(encoded, protocolVersion).isEmpty()) throw new IllegalArgumentException("Invalid or unsupported parser properties");
        return encoded;
    }

    /**
     * The wire format carries an explicit root index; it is not required to be
     * zero. The in-memory graph uses node zero as its root, so normalize the
     * indices while preserving every edge and redirect.
     */
    private static List<BrigadierNode> normalizeRoot(List<BrigadierNode> nodes, int rootIndex) {
        int[] remap = new int[nodes.size()];
        remap[rootIndex] = 0;
        int next = 1;
        for (int i = 0; i < nodes.size(); i++) {
            if (i != rootIndex) remap[i] = next++;
        }

        List<BrigadierNode> normalized = new ArrayList<>(nodes.size());
        for (int newIndex = 0; newIndex < nodes.size(); newIndex++) {
            int oldIndex = newIndex == 0 ? rootIndex : findOldIndex(remap, newIndex);
            BrigadierNode node = nodes.get(oldIndex);
            List<Integer> children = node.children().stream().map(index -> remap[index]).toList();
            Integer redirect = node.redirect() == null ? null : remap[node.redirect()];
            normalized.add(new BrigadierNode(node.kind(), node.name(), children, redirect,
                    node.parser(), node.parserProperties(), node.suggestionProvider(),
                    node.executable(), node.restricted()));
        }
        return normalized;
    }

    private static int findOldIndex(int[] remap, int newIndex) {
        for (int oldIndex = 0; oldIndex < remap.length; oldIndex++) {
            if (remap[oldIndex] == newIndex) return oldIndex;
        }
        throw new IllegalArgumentException("Missing remapped node index " + newIndex);
    }

    /**
     * The first nine parser IDs are stable across the supported post-1.19
     * protocol range. Unknown IDs are rejected because parser properties
     * are not length-prefixed.
     */
    /**
     * Protocol 777 (Java 26.3) command_argument_type registry.
     * IDs are taken from the 26.3 built-in registry; do not reuse the older
     * protocol 775 table because several entries were inserted and shifted.
     */
    private static String parserIdentifier(int id, int protocolVersion) {
        if (protocolVersion >= 777) {
            return switch (id) {
                case 0 -> "brigadier:bool";
                case 1 -> "brigadier:float";
                case 2 -> "brigadier:double";
                case 3 -> "brigadier:integer";
                case 4 -> "brigadier:long";
                case 5 -> "brigadier:string";
                case 6 -> "minecraft:entity";
                case 7 -> "minecraft:game_profile";
                case 8 -> "minecraft:block_pos";
                case 9 -> "minecraft:column_pos";
                case 10 -> "minecraft:vec3";
                case 11 -> "minecraft:vec2";
                case 12 -> "minecraft:block_state";
                case 13 -> "minecraft:block_predicate";
                case 14 -> "minecraft:item_stack";
                case 15 -> "minecraft:item_predicate";
                case 16 -> "minecraft:team_color";
                case 17 -> "minecraft:hex_color";
                case 18 -> "minecraft:component";
                case 19 -> "minecraft:style";
                case 20 -> "minecraft:message";
                case 21 -> "minecraft:nbt_compound_tag";
                case 22 -> "minecraft:nbt_tag";
                case 23 -> "minecraft:nbt_path";
                case 24 -> "minecraft:objective";
                case 25 -> "minecraft:objective_criteria";
                case 26 -> "minecraft:operation";
                case 27 -> "minecraft:particle";
                case 28 -> "minecraft:angle";
                case 29 -> "minecraft:rotation";
                case 30 -> "minecraft:scoreboard_slot";
                case 31 -> "minecraft:score_holder";
                case 32 -> "minecraft:swizzle";
                case 33 -> "minecraft:team";
                case 34 -> "minecraft:item_slot";
                case 35 -> "minecraft:item_slots";
                case 36 -> "minecraft:resource_location";
                case 37 -> "minecraft:function";
                case 38 -> "minecraft:entity_anchor";
                case 39 -> "minecraft:int_range";
                case 40 -> "minecraft:float_range";
                case 41 -> "minecraft:dimension";
                case 42 -> "minecraft:gamemode";
                case 43 -> "minecraft:time";
                case 44 -> "minecraft:resource_or_tag";
                case 45 -> "minecraft:resource_or_tag_key";
                case 46 -> "minecraft:resource";
                case 47 -> "minecraft:resource_key";
                case 48 -> "minecraft:resource_selector";
                case 49 -> "minecraft:template_mirror";
                case 50 -> "minecraft:template_rotation";
                case 51 -> "minecraft:heightmap";
                case 52 -> "minecraft:loot_table";
                case 53 -> "minecraft:loot_predicate";
                case 54 -> "minecraft:loot_modifier";
                case 55 -> "minecraft:context_float_provider";
                case 56 -> "minecraft:context_int_provider";
                case 57 -> "minecraft:slot_source";
                case 58 -> "minecraft:dialog";
                case 59 -> "minecraft:feature";
                case 60 -> "minecraft:swing_animation";
                case 61 -> "minecraft:uuid";
                default -> null;
            };
        }
        return switch (id) {
            case 0 -> "brigadier:bool";
            case 1 -> "brigadier:float";
            case 2 -> "brigadier:double";
            case 3 -> "brigadier:integer";
            case 4 -> "brigadier:long";
            case 5 -> "brigadier:string";
            case 6 -> "minecraft:entity";
            case 7 -> "minecraft:game_profile";
            case 8 -> "minecraft:block_pos";
            default -> null;
        };
    }

    private static int parserId(String parser, int protocolVersion) {
        if (protocolVersion >= 777) {
            return switch (parser) {
                case "brigadier:bool" -> 0;
                case "brigadier:float" -> 1;
                case "brigadier:double" -> 2;
                case "brigadier:integer" -> 3;
                case "brigadier:long" -> 4;
                case "brigadier:string" -> 5;
                case "minecraft:entity" -> 6;
                case "minecraft:game_profile" -> 7;
                case "minecraft:block_pos" -> 8;
                case "minecraft:column_pos" -> 9;
                case "minecraft:vec3" -> 10;
                case "minecraft:vec2" -> 11;
                case "minecraft:block_state" -> 12;
                case "minecraft:block_predicate" -> 13;
                case "minecraft:item_stack" -> 14;
                case "minecraft:item_predicate" -> 15;
                case "minecraft:team_color" -> 16;
                case "minecraft:hex_color" -> 17;
                case "minecraft:component" -> 18;
                case "minecraft:style" -> 19;
                case "minecraft:message" -> 20;
                case "minecraft:nbt_compound_tag" -> 21;
                case "minecraft:nbt_tag" -> 22;
                case "minecraft:nbt_path" -> 23;
                case "minecraft:objective" -> 24;
                case "minecraft:objective_criteria" -> 25;
                case "minecraft:operation" -> 26;
                case "minecraft:particle" -> 27;
                case "minecraft:angle" -> 28;
                case "minecraft:rotation" -> 29;
                case "minecraft:scoreboard_slot" -> 30;
                case "minecraft:score_holder" -> 31;
                case "minecraft:swizzle" -> 32;
                case "minecraft:team" -> 33;
                case "minecraft:item_slot" -> 34;
                case "minecraft:item_slots" -> 35;
                case "minecraft:resource_location" -> 36;
                case "minecraft:function" -> 37;
                case "minecraft:entity_anchor" -> 38;
                case "minecraft:int_range" -> 39;
                case "minecraft:float_range" -> 40;
                case "minecraft:dimension" -> 41;
                case "minecraft:gamemode" -> 42;
                case "minecraft:time" -> 43;
                case "minecraft:resource_or_tag" -> 44;
                case "minecraft:resource_or_tag_key" -> 45;
                case "minecraft:resource" -> 46;
                case "minecraft:resource_key" -> 47;
                case "minecraft:resource_selector" -> 48;
                case "minecraft:template_mirror" -> 49;
                case "minecraft:template_rotation" -> 50;
                case "minecraft:heightmap" -> 51;
                case "minecraft:loot_table" -> 52;
                case "minecraft:loot_predicate" -> 53;
                case "minecraft:loot_modifier" -> 54;
                case "minecraft:context_float_provider" -> 55;
                case "minecraft:context_int_provider" -> 56;
                case "minecraft:slot_source" -> 57;
                case "minecraft:dialog" -> 58;
                case "minecraft:feature" -> 59;
                case "minecraft:swing_animation" -> 60;
                case "minecraft:uuid" -> 61;
                default -> -1;
            };
        }
        return switch (parser) {
            case "brigadier:bool" -> 0;
            case "brigadier:float" -> 1;
            case "brigadier:double" -> 2;
            case "brigadier:integer" -> 3;
            case "brigadier:long" -> 4;
            case "brigadier:string" -> 5;
            case "minecraft:entity" -> 6;
            case "minecraft:game_profile" -> 7;
            case "minecraft:block_pos" -> 8;
            default -> -1;
        };
    }

    private static byte[] readParserProperties(Reader in, String parser, int protocolVersion) {
        int start = in.position();
        switch (parser) {
            case "brigadier:bool" -> { }
            case "minecraft:game_profile", "minecraft:block_pos", "minecraft:column_pos",
                    "minecraft:vec3", "minecraft:vec2", "minecraft:block_state",
                    "minecraft:block_predicate", "minecraft:item_stack", "minecraft:item_predicate",
                    "minecraft:team_color", "minecraft:hex_color", "minecraft:component",
                    "minecraft:style", "minecraft:message", "minecraft:color", "minecraft:nbt",
                    "minecraft:nbt_tag", "minecraft:nbt_compound_tag", "minecraft:objective", "minecraft:objective_criteria",
                    "minecraft:operation", "minecraft:particle", "minecraft:angle", "minecraft:rotation",
                    "minecraft:scoreboard_slot", "minecraft:swizzle", "minecraft:team",
                    "minecraft:item_slot", "minecraft:item_slots", "minecraft:resource_location",
                    "minecraft:function", "minecraft:entity_anchor", "minecraft:int_range",
                    "minecraft:float_range", "minecraft:dimension", "minecraft:gamemode",
                    "minecraft:template_mirror", "minecraft:template_rotation", "minecraft:heightmap",
                    "minecraft:loot_table", "minecraft:loot_predicate", "minecraft:loot_modifier",
                    "minecraft:context_float_provider", "minecraft:context_int_provider",
                    "minecraft:slot_source", "minecraft:dialog", "minecraft:feature",
                    "minecraft:swing_animation", "minecraft:uuid", "minecraft:mob_effect",
                    "minecraft:entity_summon", "minecraft:nbt_path" -> { }
            case "brigadier:string" -> {
                int mode = in.readVarInt();
                if (mode < 0 || mode > 2) throw new IllegalArgumentException("Invalid string mode");
            }
            case "brigadier:integer", "brigadier:float",
                    "brigadier:long", "brigadier:double" -> {
                int flags = in.readUnsignedByte();
                if ((flags & ~0x03) != 0) throw new IllegalArgumentException("Unknown numeric flags");
                int width = switch (parser) {
                    case "brigadier:integer", "brigadier:float" -> 4;
                    default -> 8;
                };
                if ((flags & 0x01) != 0) in.skip(width);
                if ((flags & 0x02) != 0) in.skip(width);
            }
            case "minecraft:entity", "minecraft:score_holder" -> in.skip(1);
            // Registry-backed command arguments serialize their registry key as an Identifier.
            case "minecraft:resource_or_tag", "minecraft:resource_or_tag_key",
                    "minecraft:resource", "minecraft:resource_key",
                    "minecraft:resource_selector" -> in.readString();
            case "minecraft:time" -> { if (protocolVersion < 765) return null; in.skip(4); }
            default -> { return null; }
        }
        return in.copyRange(start, in.position());
    }

    private static boolean isSupportedParser(String parser, int protocolVersion) {
        return switch (parser) {
            case "brigadier:bool", "brigadier:string", "brigadier:integer",
                    "brigadier:float", "brigadier:long", "brigadier:double",
                    "minecraft:entity", "minecraft:score_holder",
                    "minecraft:game_profile", "minecraft:block_pos", "minecraft:column_pos",
                    "minecraft:vec3", "minecraft:vec2", "minecraft:block_state",
                    "minecraft:block_predicate", "minecraft:item_stack", "minecraft:item_predicate",
                    "minecraft:team_color", "minecraft:hex_color", "minecraft:component",
                    "minecraft:style", "minecraft:message", "minecraft:color", "minecraft:nbt",
                    "minecraft:nbt_tag", "minecraft:nbt_compound_tag", "minecraft:objective", "minecraft:objective_criteria",
                    "minecraft:operation", "minecraft:particle", "minecraft:angle", "minecraft:rotation",
                    "minecraft:scoreboard_slot", "minecraft:swizzle", "minecraft:team",
                    "minecraft:item_slot", "minecraft:item_slots", "minecraft:resource_location",
                    "minecraft:function", "minecraft:entity_anchor", "minecraft:int_range",
                    "minecraft:float_range", "minecraft:dimension", "minecraft:gamemode",
                    "minecraft:resource_or_tag", "minecraft:resource_or_tag_key",
                    "minecraft:resource", "minecraft:resource_key", "minecraft:resource_selector",
                    "minecraft:template_mirror", "minecraft:template_rotation", "minecraft:heightmap",
                    "minecraft:loot_table", "minecraft:loot_predicate", "minecraft:loot_modifier",
                    "minecraft:context_float_provider", "minecraft:context_int_provider",
                    "minecraft:slot_source", "minecraft:dialog", "minecraft:feature",
                    "minecraft:swing_animation", "minecraft:uuid", "minecraft:mob_effect",
                    "minecraft:entity_summon", "minecraft:nbt_path" -> true;
            case "minecraft:time" -> protocolVersion >= 765;
            default -> false;
        };
    }

    private static final class Reader {
        private final byte[] data;
        private int index;

        private Reader(byte[] data) { this.data = data; }
        private int position() { return index; }
        private int remaining() { return data.length - index; }

        private int readUnsignedByte() {
            require(1);
            return data[index++] & 0xff;
        }

        private int readVarInt() {
            int value = 0;
            int shift = 0;
            while (shift < 35) {
                int part = readUnsignedByte();
                value |= (part & 0x7f) << shift;
                if ((part & 0x80) == 0) return value;
                shift += 7;
            }
            throw new IllegalArgumentException("VarInt too big");
        }

        private String readString() {
            int length = readVarInt();
            if (length < 0 || length > MAX_STRING_BYTES) throw new IllegalArgumentException("Invalid string length");
            require(length);
            String value = new String(data, index, length, StandardCharsets.UTF_8);
            index += length;
            return value;
        }

        private void skip(int length) {
            if (length < 0) throw new IllegalArgumentException("Negative skip");
            require(length);
            index += length;
        }

        private void require(int length) {
            if (length > remaining()) throw new IllegalArgumentException("Truncated command payload");
        }

        private byte[] copyRange(int start, int end) {
            return java.util.Arrays.copyOfRange(data, start, end);
        }
    }

    private static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void writeByte(int value) { out.write(value); }
        private void writeBytes(byte[] bytes) { out.writeBytes(bytes); }

        private void writeVarInt(int value) {
            if (value < 0) throw new IllegalArgumentException("Negative VarInt");
            do {
                int part = value & 0x7f;
                value >>>= 7;
                if (value != 0) part |= 0x80;
                out.write(part);
            } while (value != 0);
        }

        private void writeString(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            writeVarInt(bytes.length);
            writeBytes(bytes);
        }

        private byte[] toByteArray() { return out.toByteArray(); }
    }
}
