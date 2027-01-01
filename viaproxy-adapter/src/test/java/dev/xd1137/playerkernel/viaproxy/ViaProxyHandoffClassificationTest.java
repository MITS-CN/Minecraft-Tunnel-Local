package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.handoff.HandoffException;
import dev.xd1137.playerkernel.packet.ProtocolState;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

class ViaProxyHandoffClassificationTest {
    @Test
    void targetConnectionFailureDuringHandshakeStaysConnectFailed() {
        final Throwable socket = new IllegalStateException("Connection refused");
        final HandoffException failure = ViaProxyHandoffDriver.classifyTargetFailure(
                ProtocolState.HANDSHAKING, socket);

        assertEquals(HandoffException.Reason.TARGET_CONNECT_FAILED, failure.reason());
        assertSame(socket, failure.getCause());
    }

    @Test
    void targetClosureDuringLoginIsReportedAsLoginFailure() {
        final Throwable reset = new IllegalStateException("Connection reset");
        final HandoffException failure = ViaProxyHandoffDriver.classifyTargetFailure(
                ProtocolState.LOGIN, reset);

        assertEquals(HandoffException.Reason.TARGET_LOGIN_FAILED, failure.reason());
        assertSame(reset, failure.getCause());
    }

    @Test
    void targetClosureDuringConfigurationKeepsExactStage() {
        final Throwable reset = new IllegalStateException("Connection reset");
        final HandoffException failure = ViaProxyHandoffDriver.classifyTargetFailure(
                ProtocolState.CONFIGURATION, reset);

        assertEquals(HandoffException.Reason.TARGET_CONFIGURATION_FAILED, failure.reason());
        assertSame(reset, failure.getCause());
    }

    @Test
    void targetClosureAfterEnteringPlayIsDisconnectedNotLogin() {
        final Throwable reset = new IllegalStateException("Connection reset");
        final HandoffException failure = ViaProxyHandoffDriver.classifyTargetFailure(
                ProtocolState.PLAY, reset);

        assertEquals(HandoffException.Reason.TARGET_DISCONNECTED, failure.reason());
        assertSame(reset, failure.getCause());
    }

    @Test
    void onlineAuthenticationIsNeverClassifiedAsTransientStageFailure() {
        final Throwable encryption = new IllegalStateException(
                "backend requires online authentication (serverId=test)");
        final HandoffException failure = ViaProxyHandoffDriver.classifyTargetFailure(
                ProtocolState.LOGIN, encryption);

        assertEquals(HandoffException.Reason.UNSUPPORTED_IDENTITY, failure.reason());
        assertInstanceOf(IllegalStateException.class, failure.getCause());
    }

    @Test
    void unwrappedTargetErrorsArePreserved() {
        final Throwable root = new IllegalStateException("backend rejected LOGIN");
        final HandoffException failure = ViaProxyHandoffDriver.classifyTargetFailure(
                ProtocolState.LOGIN, new CompletionException(root));

        assertSame(root, failure.getCause());
        assertEquals("target LOGIN failed", failure.getMessage());
    }
}
