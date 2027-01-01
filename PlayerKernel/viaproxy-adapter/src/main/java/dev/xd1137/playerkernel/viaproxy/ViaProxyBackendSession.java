package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.packet.PacketDirection;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.PacketEventDispatcher;
import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendSessionHandle;
import dev.xd1137.playerkernel.session.SessionLifecycleState;
import net.raphimc.netminecraft.packet.Packet;

import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Application-facing ViaProxy backend session.
 *
 * It exposes NetMinecraft packets while keeping ProxyConnection, Netty channels,
 * and the PlayerKernel transport runtime private to the adapter.
 */
public final class ViaProxyBackendSession {
    private final BackendSessionHandle<Packet> handle;
    private final ViaProxyBackendTransport transport;
    private final ViaProxyBackendSessionManager manager;
    private final CompletionStage<Void> ready;

    ViaProxyBackendSession(
            final BackendSessionHandle<Packet> handle,
            final ViaProxyBackendTransport transport,
            final ViaProxyBackendSessionManager manager,
            final CompletionStage<Void> ready
    ) {
        this.handle = Objects.requireNonNull(handle, "handle");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.manager = Objects.requireNonNull(manager, "manager");
        this.ready = Objects.requireNonNull(ready, "ready");
    }

    public BackendSessionHandle<Packet> handle() {
        return this.handle;
    }

    ViaProxyBackendTransport transport() {
        return this.transport;
    }

    /** Completes after the secondary TCP connection and initial LOGIN hello are sent. */
    public CompletionStage<Void> ready() {
        return this.ready;
    }

    /** Starts connecting after the caller has installed its packet subscriptions/routes. */
    public CompletionStage<Void> connect() {
        return this.manager.connect(this.id());
    }

    public PacketEventDispatcher.Subscription subscribe(
            final Consumer<PacketEnvelope<Packet>> listener
    ) {
        return this.handle.subscribe(listener);
    }

    public PacketEventDispatcher.Subscription subscribe(
            final Consumer<PacketEnvelope<Packet>> listener,
            final Consumer<Throwable> errorHandler
    ) {
        return this.handle.subscribe(listener, errorHandler);
    }

    /**
     * Forwards matching packets from the primary client's serverbound stream into this
     * secondary session. The primary packet continues to its original backend unchanged.
     */
    public PacketRoutingSubscription routePrimaryPackets(final Predicate<Packet> filter) {
        return this.manager.routePrimaryPackets(this.id(), filter, Throwable::printStackTrace);
    }

    /** Same as routePrimaryPackets(Predicate), with an explicit asynchronous send-error handler. */
    public PacketRoutingSubscription routePrimaryPackets(
            final Predicate<Packet> filter,
            final Consumer<Throwable> errorHandler
    ) {
        return this.manager.routePrimaryPackets(this.id(), filter, errorHandler);
    }

    /** Sends a typed NetMinecraft packet using the secondary channel's current registry. */
    public CompletionStage<Void> send(final Packet packet) {
        Objects.requireNonNull(packet, "packet");
        try {
            return this.handle.send(this.transport.envelope(PacketDirection.SERVERBOUND, packet));
        } catch (final Throwable error) {
            return java.util.concurrent.CompletableFuture.failedFuture(error);
        }
    }

    /** Sends a prebuilt envelope; session, direction, protocol version and phase are validated. */
    public CompletionStage<Void> send(final PacketEnvelope<Packet> packet) {
        return this.handle.send(packet);
    }

    public java.util.UUID id() {
        return this.handle.id();
    }

    public dev.xd1137.playerkernel.session.BackendEndpoint endpoint() {
        return this.handle.endpoint();
    }

    public SessionLifecycleState lifecycleState() {
        return this.handle.lifecycleState();
    }

    public boolean isConnected() {
        return this.handle.isConnected();
    }

    public ProtocolState protocolState() {
        return this.handle.protocolState();
    }

    public java.util.Optional<Throwable> failure() {
        return this.handle.failure();
    }

    public CompletionStage<Void> closeAsync() {
        return this.manager.close(this.id());
    }
}
