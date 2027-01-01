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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BackendSessionRuntimeTest {
    @Test
    void connectsSendsPublishesInboundPacketsAndClosesOwnedConnection() {
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final FakeConnection connection = new FakeConnection();
        final FakeTransport transport = new FakeTransport(
                CompletableFuture.<BackendConnection<String>>completedFuture(connection)
        );
        final BackendSessionRuntime<String> runtime = new BackendSessionRuntime<>(session, transport);
        final List<PacketEnvelope<String>> received = new ArrayList<>();
        runtime.packetEvents().subscribe(received::add);

        runtime.connect().toCompletableFuture().join();
        assertEquals(SessionLifecycleState.CONNECTED, session.lifecycleState());

        final PacketEnvelope<String> inbound = packet(
                session.id(), PacketDirection.CLIENTBOUND, "backend-packet"
        );
        transport.receiver.receive(inbound);
        assertEquals(List.of(inbound), received);

        final PacketEnvelope<String> outbound = packet(
                session.id(), PacketDirection.SERVERBOUND, "client-packet"
        );
        runtime.send(outbound).toCompletableFuture().join();
        assertEquals(List.of(outbound), connection.sent);

        runtime.closeAsync().toCompletableFuture().join();
        runtime.closeAsync().toCompletableFuture().join();
        assertEquals(1, connection.closeCalls.get());
        assertEquals(SessionLifecycleState.CLOSED, session.lifecycleState());
    }

    @Test
    void closingDuringConnectClosesLateConnectionExactlyOnce() {
        final CompletableFuture<BackendConnection<String>> pending = new CompletableFuture<>();
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final BackendSessionRuntime<String> runtime = new BackendSessionRuntime<>(
                session, new FakeTransport(pending)
        );

        final CompletionStage<Void> connecting = runtime.connect();
        final CompletionStage<Void> closing = runtime.closeAsync();
        assertEquals(SessionLifecycleState.CLOSING, session.lifecycleState());

        final FakeConnection connection = new FakeConnection();
        pending.complete(connection);

        connecting.toCompletableFuture().join();
        closing.toCompletableFuture().join();
        assertEquals(1, connection.closeCalls.get());
        assertEquals(SessionLifecycleState.CLOSED, session.lifecycleState());
    }

    @Test
    void failedConnectMovesSessionToFailed() {
        final RuntimeException failure = new RuntimeException("connection refused");
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final BackendSessionRuntime<String> runtime = new BackendSessionRuntime<>(
                session, new FakeTransport(CompletableFuture.failedFuture(failure))
        );

        assertThrows(RuntimeException.class, () -> runtime.connect().toCompletableFuture().join());
        assertEquals(SessionLifecycleState.FAILED, session.lifecycleState());
        assertSame(failure, session.failure().orElseThrow());
    }

    @Test
    void unexpectedRemoteCloseFailsSessionButStillAllowsResourceCleanup() {
        final FakeConnection connection = new FakeConnection();
        final FakeTransport transport = new FakeTransport(
                CompletableFuture.<BackendConnection<String>>completedFuture(connection)
        );
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final BackendSessionRuntime<String> runtime = new BackendSessionRuntime<>(session, transport);

        runtime.connect().toCompletableFuture().join();
        transport.receiver.onClosed();

        assertEquals(SessionLifecycleState.FAILED, session.lifecycleState());
        runtime.closeAsync().toCompletableFuture().join();
        assertEquals(1, connection.closeCalls.get());
        assertEquals(SessionLifecycleState.FAILED, session.lifecycleState());
    }

    @Test
    void rejectsPacketsThatBelongToAnotherSessionOrHaveWrongDirection() {
        final BackendSession session = new BackendSession(new BackendEndpoint("localhost", 25565));
        final FakeTransport transport = new FakeTransport(
                CompletableFuture.<BackendConnection<String>>completedFuture(new FakeConnection())
        );
        final BackendSessionRuntime<String> runtime = new BackendSessionRuntime<>(session, transport);
        runtime.connect().toCompletableFuture().join();

        assertThrows(IllegalArgumentException.class, () -> transport.receiver.receive(
                packet(UUID.randomUUID(), PacketDirection.CLIENTBOUND, "foreign")
        ));
        assertThrows(IllegalArgumentException.class, () -> transport.receiver.receive(
                packet(session.id(), PacketDirection.SERVERBOUND, "wrong-direction")
        ));
        assertThrows(java.util.concurrent.CompletionException.class, () -> runtime.send(
                packet(UUID.randomUUID(), PacketDirection.SERVERBOUND, "foreign")
        ).toCompletableFuture().join());
        assertThrows(java.util.concurrent.CompletionException.class, () -> runtime.send(
                packet(session.id(), PacketDirection.CLIENTBOUND, "wrong-direction")
        ).toCompletableFuture().join());
    }

    private static PacketEnvelope<String> packet(
            final UUID sessionId,
            final PacketDirection direction,
            final String value
    ) {
        return new PacketEnvelope<>(
                sessionId, direction, ProtocolState.PLAY, 777, 0x01,
                "TEST_PACKET", value, new byte[]{1, 2, 3}
        );
    }

    private static final class FakeTransport implements BackendTransport<String> {
        private final CompletionStage<BackendConnection<String>> result;
        private PacketReceiver<String> receiver;

        private FakeTransport(final CompletionStage<BackendConnection<String>> result) {
            this.result = result;
        }

        @Override
        public CompletionStage<BackendConnection<String>> connect(
                final BackendEndpoint endpoint,
                final PacketReceiver<String> inboundPacketReceiver
        ) {
            this.receiver = inboundPacketReceiver;
            return this.result;
        }
    }

    private static final class FakeConnection implements BackendConnection<String> {
        private final List<PacketEnvelope<String>> sent = new ArrayList<>();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private boolean open = true;

        @Override
        public CompletionStage<Void> send(final PacketEnvelope<String> packet) {
            if (!this.open) {
                return CompletableFuture.failedFuture(new IllegalStateException("closed"));
            }
            this.sent.add(packet);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> close() {
            this.closeCalls.incrementAndGet();
            this.open = false;
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean isOpen() {
            return this.open;
        }
    }
}
