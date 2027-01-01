package dev.xd1137.playerkernel.viaproxy.command;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class InMemorySessionManagerTest {
    private final InMemorySessionManager sessions = new InMemorySessionManager();

    @Test
    void registersFindsAndRemovesSession() {
        UUID id = UUID.randomUUID();
        CommandSession session = new CommandSession(id, "Player", new Object(), "lobby", 765, 1);
        sessions.register(session);

        assertSame(session, sessions.find(id).orElseThrow());
        assertSame(session, sessions.findByName("player").orElseThrow());
        assertTrue(sessions.unregister(id));
        assertTrue(sessions.find(id).isEmpty());
    }

    @Test
    void updatesBackendWithoutChangingConnectionIdentity() {
        UUID id = UUID.randomUUID();
        CommandSession session = new CommandSession(id, "Player", new Object(), "lobby", 765, 1);
        sessions.register(session);

        assertTrue(sessions.updateBackendServer(id, "survival"));
        CommandSession updated = sessions.find(id).orElseThrow();
        assertEquals("survival", updated.backendServer());
        assertEquals(id, updated.id());
        assertEquals(765, updated.protocolVersion());
    }

    @Test
    void returnsImmutableSnapshotAndClearsSessions() {
        sessions.register(new CommandSession(UUID.randomUUID(), "Player", null, null, 765, 1));
        assertThrows(UnsupportedOperationException.class, () -> sessions.sessions().clear());
        sessions.clear();
        assertTrue(sessions.sessions().isEmpty());
    }
}
