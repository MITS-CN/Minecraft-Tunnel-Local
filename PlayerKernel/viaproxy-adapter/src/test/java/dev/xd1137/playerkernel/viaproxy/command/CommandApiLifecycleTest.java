package dev.xd1137.playerkernel.viaproxy.command;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CommandApiLifecycleTest {
    @AfterEach
    void cleanup() {
        CommandAPI.shutdown();
    }

    @Test
    void exposesOneSharedRegistryAfterInitialization() {
        CommandAPI api = CommandAPI.initialize();
        assertSame(api, CommandAPI.get());
        assertNotNull(api.commands());
    }

    @Test
    void rejectsAccessBeforeInitialization() {
        assertThrows(IllegalStateException.class, CommandAPI::get);
    }

    @Test
    void rejectsDoubleInitialization() {
        CommandAPI.initialize();
        assertThrows(IllegalStateException.class, CommandAPI::initialize);
    }
}
