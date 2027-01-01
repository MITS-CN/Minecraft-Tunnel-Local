package dev.xd1137.playerkernel.session;

import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.PacketEventDispatcher;
import dev.xd1137.playerkernel.packet.ProtocolState;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Public application-facing view of one independently managed backend session.
 *
 * The handle exposes packet events and outbound packet submission without exposing
 * the underlying transport connection or its implementation-specific channel.
 */
public final class BackendSessionHandle<P> {
    private final BackendSessionRuntime<P> runtime;

    BackendSessionHandle(final BackendSessionRuntime<P> runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    public UUID id() {
        return this.runtime.session().id();
    }

    public BackendEndpoint endpoint() {
        return this.runtime.session().endpoint();
    }

    public SessionLifecycleState lifecycleState() {
        return this.runtime.session().lifecycleState();
    }

    public ProtocolState protocolState() {
        return this.runtime.session().protocolState();
    }

    public Optional<Throwable> failure() {
        return this.runtime.session().failure();
    }

    public boolean isConnected() {
        return this.lifecycleState() == SessionLifecycleState.CONNECTED;
    }

    /** Subscribe to packets received from this backend session. */
    public PacketEventDispatcher.Subscription subscribe(
            final Consumer<PacketEnvelope<P>> listener
    ) {
        return this.runtime.packetEvents().subscribe(listener);
    }

    /** Subscribe with a callback-failure handler; listener failures do not interrupt packet dispatch. */
    public PacketEventDispatcher.Subscription subscribe(
            final Consumer<PacketEnvelope<P>> listener,
            final Consumer<Throwable> errorHandler
    ) {
        return this.runtime.packetEvents().subscribe(listener, errorHandler);
    }

    /** Send a serverbound packet through this session's owned backend connection. */
    public CompletionStage<Void> send(final PacketEnvelope<P> packet) {
        return this.runtime.send(packet);
    }

    /** Close this session and release its owned transport resources. */
    public CompletionStage<Void> closeAsync() {
        return this.runtime.closeAsync();
    }
}
