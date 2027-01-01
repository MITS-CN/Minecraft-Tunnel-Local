package dev.xd1137.playerkernel.session;

import dev.xd1137.playerkernel.packet.PacketDirection;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.transport.BackendConnection;
import dev.xd1137.playerkernel.transport.BackendTransport;
import dev.xd1137.playerkernel.transport.PacketReceiver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.junit.jupiter.api.Assertions.*;

class BackendSessionHandleTest {
    @Test
    void handleExposesSessionStateEventsAndOutboundSendWithoutTransportAccess() {
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final FakeConnection connection = new FakeConnection();
        final BackendSessionRuntime<String> runtime = new BackendSessionRuntime<>(
                session, new FakeTransport(connection)
        );
        final BackendSessionHandle<String> handle = runtime.handle();
        final List<PacketEnvelope<String>> received = new ArrayList<>();
        handle.subscribe(received::add);

        runtime.connect().toCompletableFuture().join();
        assertEquals(session.id(), handle.id());
        assertEquals(session.endpoint(), handle.endpoint());
        assertEquals(SessionLifecycleState.CONNECTED, handle.lifecycleState());
        assertEquals(ProtocolState.HANDSHAKING, handle.protocolState());
        assertTrue(handle.isConnected());

        final PacketEnvelope<String> inbound = packet(session.id(), PacketDirection.CLIENTBOUND, "inbound");
        connection.receiver.receive(inbound);
        assertEquals(List.of(inbound), received);

        final PacketEnvelope<String> outbound = packet(session.id(), PacketDirection.SERVERBOUND, "outbound");
        handle.send(outbound).toCompletableFuture().join();
        assertEquals(List.of(outbound), connection.sent);

        handle.closeAsync().toCompletableFuture().join();
        assertEquals(SessionLifecycleState.CLOSED, handle.lifecycleState());
        assertFalse(handle.isConnected());
    }

    @Test
    void registryFindsAndClosesRegisteredSessions() {
        final BackendSessionRuntime<String> firstRuntime = runtime();
        final BackendSessionRuntime<String> secondRuntime = runtime();
        final BackendSessionHandle<String> first = firstRuntime.handle();
        final BackendSessionHandle<String> second = secondRuntime.handle();
        final BackendSessionRegistry<String> registry = new BackendSessionRegistry<>();
        registry.register(first);
        registry.register(second);

        assertSame(first, registry.find(first.id()).orElseThrow());
        assertEquals(2, registry.sessions().size());
        assertThrows(IllegalStateException.class, () -> registry.register(first));

        registry.closeAll().toCompletableFuture().join();
        assertEquals(0, registry.size());
        assertEquals(SessionLifecycleState.CLOSED, first.lifecycleState());
        assertEquals(SessionLifecycleState.CLOSED, second.lifecycleState());
    }

    private static BackendSessionRuntime<String> runtime() {
        return new BackendSessionRuntime<>(
                new BackendSession(new BackendEndpoint("localhost", 25565)),
                new FakeTransport(new FakeConnection())
        );
    }

    private static PacketEnvelope<String> packet(
            final UUID sessionId,
            final PacketDirection direction,
            final String value
    ) {
        return new PacketEnvelope<>(
                sessionId, direction, ProtocolState.PLAY, 777, 1,
                "TEST_PACKET", value, new byte[]{1}
        );
    }

    private static final class FakeTransport implements BackendTransport<String> {
        private final FakeConnection connection;

        private FakeTransport(final FakeConnection connection) {
            this.connection = connection;
        }

        @Override
        public CompletionStage<BackendConnection<String>> connect(
                final BackendEndpoint endpoint,
                final PacketReceiver<String> receiver
        ) {
            this.connection.receiver = receiver;
            return CompletableFuture.completedFuture(this.connection);
        }
    }

    private static final class FakeConnection implements BackendConnection<String> {
        private final List<PacketEnvelope<String>> sent = new ArrayList<>();
        private PacketReceiver<String> receiver;
        private boolean open = true;

        @Override
        public CompletionStage<Void> send(final PacketEnvelope<String> packet) {
            this.sent.add(packet);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> close() {
            this.open = false;
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean isOpen() {
            return this.open;
        }
    }
}
