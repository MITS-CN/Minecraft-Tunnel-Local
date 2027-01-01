package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.session.BackendEndpoint;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ViaProxyConsoleCommandsTest {
    @Test
    void handoffTargetAcceptsHostAndPort() {
        final BackendEndpoint target = PlayerKernelViaProxyPlugin.parseTarget("127.0.0.1:25704");
        assertEquals("127.0.0.1", target.host());
        assertEquals(25704, target.port());
    }

    @Test
    void handoffTargetAcceptsNamedHostAndSplitsOnLastColon() {
        final BackendEndpoint target = PlayerKernelViaProxyPlugin.parseTarget("::1:25565");
        assertEquals("::1", target.host());
        assertEquals(25565, target.port());
    }

    @Test
    void handoffTargetRejectsMissingHostPortOrSeparator() {
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget(null));
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget(""));
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget("localhost"));
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget(":25565"));
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget("localhost:"));
    }

    @Test
    void handoffTargetRejectsNonNumericAndOutOfRangePorts() {
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget("localhost:abc"));
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget("localhost:0"));
        assertThrows(IllegalArgumentException.class, () -> PlayerKernelViaProxyPlugin.parseTarget("localhost:65536"));
    }
}
