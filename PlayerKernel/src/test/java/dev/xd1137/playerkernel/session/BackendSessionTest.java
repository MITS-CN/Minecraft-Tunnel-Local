package dev.xd1137.playerkernel.session;

import dev.xd1137.playerkernel.packet.ProtocolState;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BackendSessionTest {
    @Test
    void tracksTransportLifecycleWithoutMixingProtocolState() {
        final BackendSession session = new BackendSession(new BackendEndpoint("127.0.0.1", 25565));

        assertEquals(SessionLifecycleState.NEW, session.lifecycleState());
        assertEquals(ProtocolState.HANDSHAKING, session.protocolState());

        session.beginConnect();
        assertEquals(SessionLifecycleState.CONNECTING, session.lifecycleState());
        session.markConnected();

        session.advanceProtocolState(ProtocolState.LOGIN);
        session.advanceProtocolState(ProtocolState.CONFIGURATION);
        session.advanceProtocolState(ProtocolState.PLAY);

        assertEquals(SessionLifecycleState.CONNECTED, session.lifecycleState());
        assertEquals(ProtocolState.PLAY, session.protocolState());

        assertTrue(session.beginClose());
        assertFalse(session.beginClose());
        session.markClosed();
        assertEquals(SessionLifecycleState.CLOSED, session.lifecycleState());
    }

    @Test
    void permitsLegacyLoginToTransitionDirectlyToPlay() {
        final BackendSession session = connectedSession();
        session.advanceProtocolState(ProtocolState.LOGIN);
        session.advanceProtocolState(ProtocolState.PLAY);
        assertEquals(ProtocolState.PLAY, session.protocolState());
    }

    @Test
    void permitsStatusHandshakeAsAnAlternativeToLogin() {
        final BackendSession session = connectedSession();
        session.advanceProtocolState(ProtocolState.STATUS);
        assertEquals(ProtocolState.STATUS, session.protocolState());
        assertThrows(IllegalStateException.class,
                () -> session.advanceProtocolState(ProtocolState.LOGIN));
    }

    @Test
    void rejectsInvalidLifecycleAndProtocolTransitions() {
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));

        assertThrows(IllegalStateException.class, session::markConnected);
        assertThrows(IllegalStateException.class,
                () -> session.advanceProtocolState(ProtocolState.LOGIN));

        session.beginConnect();
        session.markConnected();
        assertThrows(IllegalStateException.class,
                () -> session.advanceProtocolState(ProtocolState.PLAY));
        assertThrows(IllegalStateException.class, session::beginConnect);
    }

    @Test
    void recordsFailureAndPreventsFurtherTransitions() {
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final RuntimeException cause = new RuntimeException("connect failed");

        assertTrue(session.markFailed(cause));
        assertEquals(SessionLifecycleState.FAILED, session.lifecycleState());
        assertSame(cause, session.failure().orElseThrow());
        assertFalse(session.markFailed(new RuntimeException("second failure")));
        assertFalse(session.beginClose());
        assertThrows(IllegalStateException.class, session::beginConnect);
    }

    @Test
    void acceptsAnExplicitSessionIdAndValidatesEndpoint() {
        final UUID id = UUID.randomUUID();
        final BackendSession session = new BackendSession(id, new BackendEndpoint("example.org", 25566));

        assertEquals(id, session.id());
        assertEquals("example.org", session.endpoint().host());
        assertEquals(25566, session.endpoint().port());
        assertThrows(IllegalArgumentException.class, () -> new BackendEndpoint(" ", 25565));
        assertThrows(IllegalArgumentException.class, () -> new BackendEndpoint("localhost", 0));
        assertThrows(IllegalArgumentException.class, () -> new BackendEndpoint("localhost", 65536));
    }

    private static BackendSession connectedSession() {
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        session.beginConnect();
        session.markConnected();
        return session;
    }
}
