package dev.xd1137.playerkernel.viaproxy.command;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CommandSpecTest {
    @Test
    void buildsNestedLiteralAndArgumentNodes() {
        CommandSpec spec = CommandSpec.command("music")
                .literal("play", play -> play
                        .argument("song", ArgumentKind.WORD, song -> song
                                .executes(context -> assertEquals("demo", context.requireArgument("song")))
                                .suggests(context -> java.util.List.of("demo", "test"))))
                .build();

        assertEquals("music", spec.root().name());
        assertEquals("play", spec.root().children().get(0).name());
        CommandNode song = spec.root().children().get(0).children().get(0);
        assertEquals(ArgumentKind.WORD, song.argumentKind());
        assertNotNull(song.executor());
        assertNotNull(song.suggestions());
    }

    @Test
    void rejectsArgumentWithoutKind() {
        assertThrows(NullPointerException.class,
                () -> CommandSpec.command("test").argument("value", null, null));
    }

    @Test
    void exposesImmutableChildren() {
        CommandSpec spec = CommandSpec.command("test")
                .literal("sub", null)
                .build();
        assertThrows(UnsupportedOperationException.class,
                () -> spec.root().children().clear());
    }
}
