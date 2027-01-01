package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import dev.xd1137.playerkernel.viaproxy.command.ArgumentKind;
import dev.xd1137.playerkernel.viaproxy.command.CommandSpec;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class BrigadierCommandPacketCodecTest {
    @Test
    void roundTripsFactoryGeneratedTree() {
        CommandSpec command = CommandSpec.command("music")
                .argument("track", ArgumentKind.STRING, track -> track.executes(context -> { }))
                .build();
        BrigadierCommandTree original = BrigadierCommandTreeFactory.create(command, 765);

        byte[] encoded = BrigadierCommandPacketCodec.encode(original, 765);
        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(encoded, 765).orElseThrow();

        assertEquals(original.nodes().size(), decoded.nodes().size());
        assertEquals(original.root().children(), decoded.root().children());
        assertEquals("music", decoded.nodes().get(1).name());
        assertEquals("track", decoded.nodes().get(2).name());
        assertEquals("brigadier:string", decoded.nodes().get(2).parser());
        assertArrayEquals(new byte[]{1}, decoded.nodes().get(2).parserProperties());
        assertTrue(decoded.nodes().get(2).executable());
        assertArrayEquals(encoded, BrigadierCommandPacketCodec.encode(decoded, 765));
    }

    @Test
    void decodesProtocol774NumericParserIdsAndNonZeroRootIndex() {
        byte[] payload = java.util.HexFormat.of().parseHex((
                "07 06 00 06 70 6c 61 79 65 72 05 00 01 01 00 03 73 65 74 "
              + "06 00 03 75 72 6c 05 00 01 01 02 03 75 72 6c 05 00 "
              + "05 72 65 73 65 74 05 03 01 03 04 04 73 6b 69 6e 00 01 05 06"
        ).replace(" ", ""));

        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(payload, 774).orElseThrow();

        assertEquals(7, decoded.nodes().size());
        assertEquals(BrigadierNode.Kind.ROOT, decoded.root().kind());
        assertEquals("skin", decoded.nodes().get(6).name());
        assertEquals("player", decoded.nodes().get(1).name());
        assertEquals("brigadier:string", decoded.nodes().get(1).parser());
        assertArrayEquals(new byte[]{0}, decoded.nodes().get(1).parserProperties());
        assertEquals(java.util.List.of(6), decoded.root().children());

        byte[] reencoded = BrigadierCommandPacketCodec.encode(decoded, 774);
        BrigadierCommandTree roundTripped = BrigadierCommandPacketCodec.decode(reencoded, 774).orElseThrow();
        assertEquals(decoded.nodes().size(), roundTripped.nodes().size());
        assertEquals(decoded.root().children(), roundTripped.root().children());
        assertEquals("brigadier:string", roundTripped.nodes().get(1).parser());
    }

    @Test
    void unsupportedParserReturnsEmptyInsteadOfGuessingPropertyLength() {
        byte[] payload = new PayloadWriter()
                .varInt(2)
                .node(0, new int[]{1}, null, null, null, null)
                .node(2, new int[0], null, "value", "minecraft:unknown_parser", null)
                .varInt(0)
                .bytes();

        assertTrue(BrigadierCommandPacketCodec.decode(payload, 758).isEmpty());
    }

    @Test
    void decodesCommonVanillaZeroPropertyParsers() {
        byte[] payload = new PayloadWriter()
                .varInt(3)
                .node(0, new int[]{1, 2}, null, null, null, null)
                .node(2, new int[0], null, "player", "minecraft:game_profile", new byte[0])
                .node(2, new int[0], null, "position", "minecraft:block_pos", new byte[0])
                .varInt(0)
                .bytes();

        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(payload, 758).orElseThrow();
        assertEquals("minecraft:game_profile", decoded.nodes().get(1).parser());
        assertEquals("minecraft:block_pos", decoded.nodes().get(2).parser());
    }

    @Test
    void malformedAndTrailingPayloadsAreRejected() {
        assertTrue(BrigadierCommandPacketCodec.decode(new byte[]{(byte) 0x80}, 765).isEmpty());

        BrigadierCommandTree tree = BrigadierCommandTreeFactory.create(
                CommandSpec.command("hello").build(), 765);
        byte[] encoded = BrigadierCommandPacketCodec.encode(tree, 765);
        byte[] withTrailingByte = java.util.Arrays.copyOf(encoded, encoded.length + 1);
        assertTrue(BrigadierCommandPacketCodec.decode(withTrailingByte, 765).isEmpty());
    }

    @Test
    void decodesAndPreservesRestrictedNodeFlag() {
        byte[] payload = new PayloadWriter()
                .varInt(2)
                .node(0, new int[]{1}, null, null, null, null)
                .node(0x21, new int[0], null, "restricted", null, null)
                .varInt(0)
                .bytes();

        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(payload, 777).orElseThrow();
        BrigadierNode restricted = decoded.nodes().get(1);
        assertEquals("restricted", restricted.name());
        assertTrue(restricted.restricted());

        byte[] encoded = BrigadierCommandPacketCodec.encode(decoded, 777);
        assertArrayEquals(payload, encoded);
        assertTrue(BrigadierCommandPacketCodec.decode(encoded, 777).orElseThrow()
                .nodes().get(1).restricted());
    }


    @Test
    void decodesProtocol777MessageParserId20() {
        byte[] payload = new PayloadWriter()
                .varInt(2)
                .node(0, new int[]{1}, null, null, null, null)
                .nodeWithParserId(2, new int[0], null, "action", 20)
                .varInt(0)
                .bytes();

        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(payload, 777).orElseThrow();

        assertEquals("action", decoded.nodes().get(1).name());
        assertEquals("minecraft:message", decoded.nodes().get(1).parser());
        assertArrayEquals(payload, BrigadierCommandPacketCodec.encode(decoded, 777));
    }

    @Test
    void protocol777UsesItsOwnRegistryForPluginStringArguments() {
        CommandSpec command = CommandSpec.command("music")
                .argument("track", ArgumentKind.STRING, track -> track.executes(context -> { }))
                .build();
        BrigadierCommandTree pluginTree = BrigadierCommandTreeFactory.create(command, 765);

        byte[] encoded = BrigadierCommandPacketCodec.encode(pluginTree, 777);
        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(encoded, 777).orElseThrow();

        assertEquals("brigadier:string", decoded.nodes().get(2).parser());
        assertArrayEquals(new byte[]{1}, decoded.nodes().get(2).parserProperties());
        assertArrayEquals(encoded, BrigadierCommandPacketCodec.encode(decoded, 777));
    }

    @Test
    void decodesProtocol777RegistryBackedArgumentProperties() {
        String[] parsers = {
                "minecraft:resource_or_tag", "minecraft:resource_or_tag_key",
                "minecraft:resource", "minecraft:resource_key", "minecraft:resource_selector"
        };
        PayloadWriter writer = new PayloadWriter()
                .varInt(parsers.length + 1)
                .node(0, new int[]{1, 2, 3, 4, 5}, null, null, null, null);
        for (int i = 0; i < parsers.length; i++) {
            writer.nodeWithParserIdAndProperties(2, new int[0], null,
                    "registry" + i, 44 + i, "minecraft:item");
        }
        byte[] encoded = writer.varInt(0).bytes();
        BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(encoded, 777).orElseThrow();
        for (int i = 0; i < parsers.length; i++) {
            BrigadierNode argument = decoded.nodes().get(i + 1);
            assertEquals(parsers[i], argument.parser());
            assertArrayEquals(new byte[]{14, 109, 105, 110, 101, 99, 114, 97, 102, 116,
                    58, 105, 116, 101, 109}, argument.parserProperties());
        }
        assertArrayEquals(encoded, BrigadierCommandPacketCodec.encode(decoded, 777));
    }

    @Test
    void decodesProtocol777NoPropertyParserTypes() {
        int[] parserIds = {
                9, 16, 17, 19, 35, 49, 50, 51, 52, 53, 54,
                55, 56, 57, 58, 59, 60, 61
        };
        for (int parserId : parserIds) {
            byte[] payload = new PayloadWriter()
                    .varInt(2)
                    .node(0, new int[]{1}, null, null, null, null)
                    .nodeWithParserId(2, new int[0], null, "value", parserId)
                    .varInt(0)
                    .bytes();
            BrigadierCommandTree decoded = BrigadierCommandPacketCodec.decode(payload, 777).orElseThrow();
            assertArrayEquals(payload, BrigadierCommandPacketCodec.encode(decoded, 777),
                    "parser ID " + parserId);
        }
    }

    @Test
    void mapsEveryProtocol777CommandArgumentRegistryId() throws Exception {
        String[] expected = {
                "brigadier:bool", "brigadier:float", "brigadier:double",
                "brigadier:integer", "brigadier:long", "brigadier:string",
                "minecraft:entity", "minecraft:game_profile", "minecraft:block_pos",
                "minecraft:column_pos", "minecraft:vec3", "minecraft:vec2",
                "minecraft:block_state", "minecraft:block_predicate", "minecraft:item_stack",
                "minecraft:item_predicate", "minecraft:team_color", "minecraft:hex_color",
                "minecraft:component", "minecraft:style", "minecraft:message",
                "minecraft:nbt_compound_tag", "minecraft:nbt_tag", "minecraft:nbt_path",
                "minecraft:objective", "minecraft:objective_criteria", "minecraft:operation",
                "minecraft:particle", "minecraft:angle", "minecraft:rotation",
                "minecraft:scoreboard_slot", "minecraft:score_holder", "minecraft:swizzle",
                "minecraft:team", "minecraft:item_slot", "minecraft:item_slots",
                "minecraft:resource_location", "minecraft:function", "minecraft:entity_anchor",
                "minecraft:int_range", "minecraft:float_range", "minecraft:dimension",
                "minecraft:gamemode", "minecraft:time", "minecraft:resource_or_tag",
                "minecraft:resource_or_tag_key", "minecraft:resource", "minecraft:resource_key",
                "minecraft:resource_selector", "minecraft:template_mirror",
                "minecraft:template_rotation", "minecraft:heightmap", "minecraft:loot_table",
                "minecraft:loot_predicate", "minecraft:loot_modifier",
                "minecraft:context_float_provider", "minecraft:context_int_provider",
                "minecraft:slot_source", "minecraft:dialog", "minecraft:feature",
                "minecraft:swing_animation", "minecraft:uuid"
        };

        java.lang.reflect.Method lookup = BrigadierCommandPacketCodec.class
                .getDeclaredMethod("parserIdentifier", int.class, int.class);
        lookup.setAccessible(true);

        for (int id = 0; id < expected.length; id++) {
            assertEquals(expected[id], lookup.invoke(null, id, 777), "parser registry ID " + id);
        }
        assertNull(lookup.invoke(null, expected.length, 777));
    }

    @Test
    void rejectsInvalidNodeMetadata() {
        byte[] reservedFlags = new PayloadWriter()
                .varInt(1)
                .node(0x40, new int[0], null, null, null, null)
                .varInt(0)
                .bytes();
        byte[] reservedNodeType = new PayloadWriter()
                .varInt(1)
                .node(3, new int[0], null, null, null, null)
                .varInt(0)
                .bytes();
        byte[] invalidChildIndex = new PayloadWriter()
                .varInt(1)
                .node(0, new int[]{1}, null, null, null, null)
                .varInt(0)
                .bytes();
        byte[] invalidRedirectIndex = new PayloadWriter()
                .varInt(1)
                .node(0x08, new int[0], 1, null, null, null)
                .varInt(0)
                .bytes();

        assertTrue(BrigadierCommandPacketCodec.decode(reservedFlags, 765).isEmpty());
        assertTrue(BrigadierCommandPacketCodec.decode(reservedNodeType, 765).isEmpty());
        assertTrue(BrigadierCommandPacketCodec.decode(invalidChildIndex, 765).isEmpty());
        assertTrue(BrigadierCommandPacketCodec.decode(invalidRedirectIndex, 765).isEmpty());
    }

    @Test
    void mergesPluginTreeWithoutReplacingBackendRootCommands() {
        byte[] backendPayload = new PayloadWriter()
                .varInt(2)
                .node(0, new int[]{1}, null, null, null, null)
                .node(1, new int[0], null, "backend", null, null)
                .varInt(0)
                .bytes();
        BrigadierCommandTree plugin = BrigadierCommandTreeFactory.create(
                CommandSpec.command("music").build(), 765);

        byte[] mergedPayload = BrigadierCommandPacketCodec
                .merge(backendPayload, java.util.List.of(plugin), 765).orElseThrow();
        BrigadierCommandTree merged = BrigadierCommandPacketCodec.decode(mergedPayload, 765).orElseThrow();

        assertEquals(java.util.List.of(1, 2), merged.root().children());
        assertEquals("backend", merged.nodes().get(1).name());
        assertEquals("music", merged.nodes().get(2).name());
    }

    @Test
    void duplicatePluginRootMakesMergeFailClosed() {
        byte[] backendPayload = new PayloadWriter()
                .varInt(2)
                .node(0, new int[]{1}, null, null, null, null)
                .node(1, new int[0], null, "music", null, null)
                .varInt(0)
                .bytes();
        BrigadierCommandTree plugin = BrigadierCommandTreeFactory.create(
                CommandSpec.command("music").build(), 765);

        assertTrue(BrigadierCommandPacketCodec
                .merge(backendPayload, java.util.List.of(plugin), 765).isEmpty());
    }

    @Test
    void preservesBackendParserPropertiesForSupportedNumericParser() {
        byte[] payload = new PayloadWriter()
                .varInt(2)
                .node(0, new int[]{1}, null, null, null, null)
                .node(2, new int[0], null, "count", "brigadier:integer", new byte[]{3, 1, 0, 0, 0, 10, 0, 0, 0})
                .varInt(0)
                .bytes();

        BrigadierNode argument = BrigadierCommandPacketCodec.decode(payload, 758).orElseThrow().nodes().get(1);
        assertArrayEquals(new byte[]{3, 1, 0, 0, 0, 10, 0, 0, 0}, argument.parserProperties());
    }

    private static final class PayloadWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        PayloadWriter varInt(int value) {
            do {
                int part = value & 0x7f;
                value >>>= 7;
                if (value != 0) part |= 0x80;
                out.write(part);
            } while (value != 0);
            return this;
        }

        PayloadWriter string(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            varInt(bytes.length);
            out.writeBytes(bytes);
            return this;
        }

        PayloadWriter node(int flags, int[] children, Integer redirect, String name,
                           String parser, byte[] properties) {
            out.write(flags);
            varInt(children.length);
            for (int child : children) varInt(child);
            if (redirect != null) varInt(redirect);
            if (name != null) string(name);
            if (parser != null) {
                string(parser);
                if (properties != null) out.writeBytes(properties);
            }
            return this;
        }

        PayloadWriter nodeWithParserId(int flags, int[] children, Integer redirect,
                                       String name, int parserId) {
            out.write(flags);
            varInt(children.length);
            for (int child : children) varInt(child);
            if (redirect != null) varInt(redirect);
            if (name != null) string(name);
            varInt(parserId);
            return this;
        }

        PayloadWriter nodeWithParserIdAndProperties(int flags, int[] children, Integer redirect,
                                                    String name, int parserId, String registry) {
            nodeWithParserId(flags, children, redirect, name, parserId);
            string(registry);
            return this;
        }

        byte[] bytes() { return out.toByteArray(); }
    }
}
