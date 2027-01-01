package dev.xd1137.playerkernel.viaproxy.command;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimpleCommandRegistryTest {
    private final SimpleCommandRegistry registry = new SimpleCommandRegistry();

    @Test
    void registersAndFindsCommand() {
        CommandSpec command = CommandSpec.command("music").build();
        registry.register("MusicPlay", command);
        assertSame(command, registry.find("music").orElseThrow());
        assertEquals(1, registry.commands().size());
    }

    @Test
    void rejectsDuplicateRootNamesAcrossOwners() {
        registry.register("MusicPlay", CommandSpec.command("music").build());
        assertThrows(IllegalStateException.class,
                () -> registry.register("OtherPlugin", CommandSpec.command("music").build()));
    }

    @Test
    void ownerCanOnlyRemoveItsOwnCommands() {
        registry.register("MusicPlay", CommandSpec.command("music").build());
        assertFalse(registry.unregister("NekoGate", "music"));
        assertTrue(registry.unregister("MusicPlay", "music"));
        assertTrue(registry.find("music").isEmpty());
    }

    @Test
    void registrationHandleIsIdempotentAndDoesNotRemoveReplacement() {
        CommandRegistry.Registration handle =
                registry.register("MusicPlay", CommandSpec.command("music").build());
        handle.close();
        handle.close();
        registry.register("OtherPlugin", CommandSpec.command("music").build());
        assertEquals(1, registry.commands().size());
    }

    @Test
    void unregisterAllOnlyRemovesMatchingOwner() {
        registry.register("MusicPlay", CommandSpec.command("music").build());
        registry.register("NekoGate", CommandSpec.command("ng").build());
        assertEquals(1, registry.unregisterAll("MusicPlay"));
        assertTrue(registry.find("ng").isPresent());
        assertTrue(registry.find("music").isEmpty());
    }
}
