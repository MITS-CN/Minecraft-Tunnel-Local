package dev.xd1137.playerkernel.viaproxy.command.runtime;

import dev.xd1137.playerkernel.viaproxy.PlayerKernelViaProxyPlugin;
import dev.xd1137.playerkernel.viaproxy.command.CommandAPI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandRuntimeTest {
    private final CommandRuntime runtime = new CommandRuntime();

    @AfterEach
    void cleanup() {
        runtime.close();
        CommandAPI.shutdown();
    }

    @Test
    void startExposesTheKernelOwnedCommandServiceAndCloseReleasesIt() {
        assertFalse(runtime.isStarted());

        runtime.start();

        assertTrue(runtime.isStarted());
        assertNotNull(CommandAPI.get().commands());
        assertNotNull(CommandAPI.get().sessions());
        assertSame(CommandAPI.get(), PlayerKernelViaProxyPlugin.commands());

        runtime.close();

        assertFalse(runtime.isStarted());
        assertThrows(IllegalStateException.class, CommandAPI::get);
    }

    @Test
    void rejectsASecondStartUntilClosedAndCanRestartAfterClose() {
        runtime.start();
        assertThrows(IllegalStateException.class, runtime::start);
        assertTrue(runtime.isStarted());

        runtime.close();
        runtime.close();
        assertFalse(runtime.isStarted());

        runtime.start();
        assertTrue(runtime.isStarted());
        assertNotNull(PlayerKernelViaProxyPlugin.commands());
    }

    @Test
    void closeBeforeStartIsANoOp() {
        runtime.close();

        assertFalse(runtime.isStarted());
        assertThrows(IllegalStateException.class, CommandAPI::get);
    }
}
