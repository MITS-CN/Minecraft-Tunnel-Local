package dev.xd1137.playerkernel.viaproxy.command;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CommandDispatcherTest {
    private final SimpleCommandRegistry registry = new SimpleCommandRegistry();
    private final CommandSession player = new CommandSession(
            UUID.randomUUID(), "Player", "sender", "lobby", 765, 1);

    @Test
    void dispatchesNestedLiteralAndTypedArgument() {
        AtomicReference<String> executed = new AtomicReference<>();
        registry.register("MusicPlay", CommandSpec.command("music")
                .literal("play", play -> play
                        .argument("song", ArgumentKind.WORD, song -> song
                                .executes(context -> executed.set(context.requireArgument("song")))))
                .build());

        CommandDispatcher dispatcher = new CommandDispatcher(registry, (session, permission) -> true);
        assertEquals(CommandDispatchResult.EXECUTED, dispatcher.dispatch(player, "/music play demo"));
        assertEquals("demo", executed.get());
    }

    @Test
    void supportsQuotedAndGreedyArguments() {
        AtomicReference<String> executed = new AtomicReference<>();
        registry.register("Test", CommandSpec.command("say")
                .argument("message", ArgumentKind.GREEDY_STRING,
                        node -> node.executes(context -> executed.set(context.requireArgument("message"))))
                .build());
        CommandDispatcher dispatcher = new CommandDispatcher(registry, (session, permission) -> true);

        assertEquals(CommandDispatchResult.EXECUTED, dispatcher.dispatch(player, "say \"hello world\" again"));
        assertEquals("hello world again", executed.get());
    }

    @Test
    void validatesNumbersAndPermissions() {
        registry.register("Test", CommandSpec.command("level")
                .requires("level.use")
                .argument("value", ArgumentKind.INTEGER, node -> node.executes(context -> {}))
                .build());

        CommandDispatcher denied = new CommandDispatcher(registry, (session, permission) -> false);
        assertEquals(CommandDispatchResult.PERMISSION_DENIED, denied.dispatch(player, "level 5"));

        CommandDispatcher allowed = new CommandDispatcher(registry, (session, permission) -> true);
        assertEquals(CommandDispatchResult.INVALID_ARGUMENT, allowed.dispatch(player, "level nope"));
        assertEquals(CommandDispatchResult.EXECUTED, allowed.dispatch(player, "level 5"));
    }

    @Test
    void suggestsRootLiteralAndDynamicArgumentValues() {
        registry.register("MusicPlay", CommandSpec.command("music")
                .literal("play", play -> play
                        .argument("song", ArgumentKind.WORD, song -> song
                                .suggests(context -> List.of("demo", "theme"))))
                .build());
        CommandDispatcher dispatcher = new CommandDispatcher(registry, (session, permission) -> true);

        assertEquals(List.of("music"), dispatcher.suggest(player, "/mu"));
        assertEquals(List.of("play"), dispatcher.suggest(player, "/music p"));
        assertEquals(List.of("demo"), dispatcher.suggest(player, "/music play d"));
        assertEquals(List.of("demo", "theme"), dispatcher.suggest(player, "/music play "));
    }

    @Test
    void hidesSuggestionsWhenPermissionIsDenied() {
        registry.register("Restricted", CommandSpec.command("secret")
                .requires("secret.use")
                .literal("open", null)
                .build());
        CommandDispatcher dispatcher = new CommandDispatcher(registry, (session, permission) -> false);
        assertTrue(dispatcher.suggest(player, "/sec").isEmpty());
        assertTrue(dispatcher.suggest(player, "/secret ").isEmpty());
    }

    @Test
    void reportsUnknownAndIncompleteCommands() {
        CommandDispatcher dispatcher = new CommandDispatcher(registry, (session, permission) -> true);
        assertEquals(CommandDispatchResult.INCOMPLETE, dispatcher.dispatch(player, ""));
        assertEquals(CommandDispatchResult.UNKNOWN_COMMAND, dispatcher.dispatch(player, "missing"));
    }
}
