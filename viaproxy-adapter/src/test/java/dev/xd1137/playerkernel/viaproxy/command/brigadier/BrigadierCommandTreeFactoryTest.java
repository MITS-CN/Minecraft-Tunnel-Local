package dev.xd1137.playerkernel.viaproxy.command.brigadier;

import dev.xd1137.playerkernel.viaproxy.command.ArgumentKind;
import dev.xd1137.playerkernel.viaproxy.command.CommandSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BrigadierCommandTreeFactoryTest {
    @Test
    void convertsNestedCommandAndPreservesExecutableFlags() {
        CommandSpec command = CommandSpec.command("music")
                .literal("play", play -> play
                        .argument("track", ArgumentKind.STRING, track -> track
                                .suggests(context -> List.of("demo"))
                                .executes(context -> { })))
                .build();

        BrigadierCommandTree tree = BrigadierCommandTreeFactory.create(command, 765);

        assertEquals(List.of(1), tree.root().children());
        BrigadierNode music = tree.nodes().get(1);
        assertEquals(BrigadierNode.Kind.LITERAL, music.kind());
        assertEquals("music", music.name());
        assertFalse(music.executable());
        assertEquals(List.of(2), music.children());

        BrigadierNode play = tree.nodes().get(2);
        assertEquals("play", play.name());
        assertEquals(List.of(3), play.children());

        BrigadierNode track = tree.nodes().get(3);
        assertEquals(BrigadierNode.Kind.ARGUMENT, track.kind());
        assertEquals("brigadier:string", track.parser());
        assertArrayEquals(new byte[]{1}, track.parserProperties());
        assertEquals("minecraft:ask_server", track.suggestionProvider());
        assertTrue(track.executable());
    }

    @Test
    void mapsEveryPublicArgumentKindToVanillaParser() {
        CommandSpec command = CommandSpec.command("args")
                .argument("word", ArgumentKind.WORD, null)
                .argument("phrase", ArgumentKind.STRING, null)
                .argument("number", ArgumentKind.INTEGER, null)
                .argument("decimal", ArgumentKind.DECIMAL, null)
                .argument("rest", ArgumentKind.GREEDY_STRING, null)
                .build();

        BrigadierCommandTree tree = BrigadierCommandTreeFactory.create(command, 393);

        assertEquals("brigadier:string", tree.nodes().get(2).parser());
        assertArrayEquals(new byte[]{0}, tree.nodes().get(2).parserProperties());
        assertEquals("brigadier:string", tree.nodes().get(3).parser());
        assertArrayEquals(new byte[]{1}, tree.nodes().get(3).parserProperties());
        assertEquals("brigadier:integer", tree.nodes().get(4).parser());
        assertArrayEquals(new byte[]{0}, tree.nodes().get(4).parserProperties());
        assertEquals("brigadier:double", tree.nodes().get(5).parser());
        assertArrayEquals(new byte[]{0}, tree.nodes().get(5).parserProperties());
        assertEquals("brigadier:string", tree.nodes().get(6).parser());
        assertArrayEquals(new byte[]{2}, tree.nodes().get(6).parserProperties());
    }

    @Test
    void rejectsProtocolsWithoutBrigadierCommandTrees() {
        assertThrows(IllegalArgumentException.class,
                () -> BrigadierCommandTreeFactory.create(CommandSpec.command("music").build(), 340));
    }
}
