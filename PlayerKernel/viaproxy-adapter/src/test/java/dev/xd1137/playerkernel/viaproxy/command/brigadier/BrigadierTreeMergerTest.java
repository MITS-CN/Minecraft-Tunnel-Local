package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BrigadierTreeMergerTest {
    private static BrigadierNode root(List<Integer> children) {
        return new BrigadierNode(BrigadierNode.Kind.ROOT, null, children,
                null, null, null, null, false);
    }

    private static BrigadierNode literal(String name, List<Integer> children, Integer redirect, boolean executable) {
        return new BrigadierNode(BrigadierNode.Kind.LITERAL, name, children,
                redirect, null, null, null, executable);
    }

    private static BrigadierCommandTree tree(BrigadierNode... nodes) {
        return new BrigadierCommandTree(List.of(nodes));
    }

    @Test
    void appendsPluginNodesAndPreservesBackendNodes() {
        BrigadierCommandTree backend = tree(
                root(List.of(1)),
                literal("ban", List.of(), null, true)
        );
        BrigadierCommandTree plugin = tree(
                root(List.of(1)),
                literal("music", List.of(2), null, false),
                new BrigadierNode(BrigadierNode.Kind.ARGUMENT, "track", List.of(),
                        null, "brigadier:string", new byte[]{2}, "minecraft:ask_server", true)
        );

        BrigadierCommandTree merged = BrigadierTreeMerger.merge(backend, List.of(plugin));

        assertEquals(List.of(1, 2), merged.root().children());
        assertEquals("ban", merged.nodes().get(1).name());
        assertEquals("music", merged.nodes().get(2).name());
        assertEquals(List.of(3), merged.nodes().get(2).children());
        assertEquals("track", merged.nodes().get(3).name());
        assertArrayEquals(new byte[]{2}, merged.nodes().get(3).parserProperties());
    }

    @Test
    void remapsRedirectTargetsWhenAppending() {
        BrigadierCommandTree backend = tree(root(List.of()));
        BrigadierCommandTree plugin = tree(
                root(List.of(1)),
                literal("alias", List.of(), 2, false),
                literal("target", List.of(), null, true)
        );

        BrigadierCommandTree merged = BrigadierTreeMerger.merge(backend, List.of(plugin));
        assertEquals(1, merged.root().children().get(0));
        assertEquals(2, merged.nodes().get(1).redirect());
        assertEquals("target", merged.nodes().get(2).name());
    }

    @Test
    void rejectsDuplicateRootNamesInsteadOfOverwritingBackendCommands() {
        BrigadierCommandTree backend = tree(root(List.of(1)), literal("help", List.of(), null, true));
        BrigadierCommandTree plugin = tree(root(List.of(1)), literal("help", List.of(), null, true));

        assertThrows(IllegalArgumentException.class,
                () -> BrigadierTreeMerger.merge(backend, List.of(plugin)));
    }

    @Test
    void rejectsInvalidNodeReferences() {
        assertThrows(IllegalArgumentException.class,
                () -> tree(root(List.of(2)), literal("broken", List.of(), null, true)));
    }
}
