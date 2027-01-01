package dev.xd1137.playerkernel.session;

import dev.xd1137.playerkernel.packet.PacketDirection;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.PacketEventDispatcher;
import dev.xd1137.playerkernel.transport.BackendConnection;
import dev.xd1137.playerkernel.transport.BackendTransport;
import dev.xd1137.playerkernel.transport.PacketReceiver;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Binds a transport implementation to one BackendSession.
 *
 * The runtime owns the returned backend connection. It never owns or forwards to a
 * primary client connection. All transport callbacks are surfaced as session events.
 */
public final class BackendSessionRuntime<P> {
    private final BackendSession session;
    private final BackendTransport<P> transport;
    private final PacketEventDispatcher<P> packetEvents = new PacketEventDispatcher<>();

    private BackendConnection<P> connection;
    private CompletableFuture<Void> connectFuture;
    private CompletableFuture<Void> closeFuture;

    public BackendSessionRuntime(
            final BackendSession session,
            final BackendTransport<P> transport
    ) {
        this.session = Objects.requireNonNull(session, "session");
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    public BackendSession session() {
        return this.session;
    }

    /** Returns the application-facing API for this runtime. */
    public BackendSessionHandle<P> handle() {
        return new BackendSessionHandle<>(this);
    }

    public PacketEventDispatcher<P> packetEvents() {
        return this.packetEvents;
    }

    /** Starts connecting once. Repeated calls are rejected rather than opening duplicate sockets. */
    public CompletionStage<Void> connect() {
        final CompletableFuture<Void> result;
        synchronized (this) {
            if (this.connectFuture != null) {
                throw new IllegalStateException("connect has already been started");
            }
            this.session.beginConnect();
            result = new CompletableFuture<>();
            this.connectFuture = result;
        }

        final CompletionStage<BackendConnection<P>> attempt;
        try {
            attempt = Objects.requireNonNull(
                    this.transport.connect(this.session.endpoint(), this.inboundReceiver()),
                    "transport returned a null connect stage"
            );
        } catch (final Throwable error) {
            this.failConnect(error, result);
            return result;
        }

        attempt.whenComplete((connected, error) -> {
            if (error != null) {
                this.failConnect(error, result);
                return;
            }
            if (connected == null) {
                this.failConnect(new NullPointerException("transport returned a null connection"), result);
                return;
            }

            boolean closeImmediately;
            synchronized (this) {
                closeImmediately = this.session.lifecycleState() != SessionLifecycleState.CONNECTING;
                if (!closeImmediately) {
                    this.connection = connected;
                    this.session.markConnected();
                }
            }

            if (closeImmediately) {
                connected.close().whenComplete((ignored, closeError) -> {
                    if (closeError != null) {
                        this.session.markFailed(closeError);
                        result.completeExceptionally(closeError);
                    } else {
                        synchronized (this) {
                            if (this.session.lifecycleState() == SessionLifecycleState.CLOSING) {
                                this.session.markClosed();
                            }
                        }
                        result.complete(null);
                    }
                });
            } else {
                result.complete(null);
            }
        });
        return result;
    }

    /** Sends a serverbound packet using this session's connection. */
    public CompletionStage<Void> send(final PacketEnvelope<P> packet) {
        Objects.requireNonNull(packet, "packet");
        if (!this.session.id().equals(packet.sessionId())) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("packet belongs to a different session")
            );
        }
        if (packet.direction() != PacketDirection.SERVERBOUND) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("only serverbound packets can be sent to a backend")
            );
        }

        final BackendConnection<P> current;
        synchronized (this) {
            current = this.connection;
        }
        if (current == null || !current.isOpen()
                || this.session.lifecycleState() != SessionLifecycleState.CONNECTED) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("backend session is not connected")
            );
        }
        try {
            return Objects.requireNonNull(current.send(packet), "connection returned a null send stage");
        } catch (final Throwable error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    /** Closes this session and its owned backend connection. Safe to call more than once. */
    public CompletionStage<Void> closeAsync() {
        final BackendConnection<P> current;
        final CompletableFuture<Void> pendingConnect;
        final CompletableFuture<Void> result;
        synchronized (this) {
            if (this.closeFuture != null) {
                return this.closeFuture;
            }
            final SessionLifecycleState lifecycle = this.session.lifecycleState();
            if (lifecycle != SessionLifecycleState.FAILED
                    && !this.session.beginClose()) {
                return CompletableFuture.completedFuture(null);
            }
            result = new CompletableFuture<>();
            this.closeFuture = result;
            current = this.connection;
            pendingConnect = current == null ? this.connectFuture : null;
            if (current == null && pendingConnect == null) {
                if (this.session.lifecycleState() == SessionLifecycleState.CLOSING) {
                    this.session.markClosed();
                }
                result.complete(null);
                return result;
            }
        }

        final CompletionStage<Void> closing;
        if (current != null) {
            closing = this.closeConnection(current);
        } else {
            closing = pendingConnect.handle((ignored, error) -> null).thenCompose(ignored -> {
                final BackendConnection<P> established;
                synchronized (this) {
                    established = this.connection;
                }
                if (established == null) {
                    return CompletableFuture.completedFuture(null);
                }
                return this.closeConnection(established);
            });
        }
        closing.whenComplete((ignored, error) -> {
            if (error == null) {
                result.complete(null);
            } else {
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    private PacketReceiver<P> inboundReceiver() {
        return new PacketReceiver<>() {
            @Override
            public void receive(final PacketEnvelope<P> packet) {
                BackendSessionRuntime.this.receive(packet);
            }

            @Override
            public void onFailure(final Throwable cause) {
                BackendSessionRuntime.this.session.markFailed(cause);
            }

            @Override
            public void onClosed() {
                synchronized (BackendSessionRuntime.this) {
                    final SessionLifecycleState state = BackendSessionRuntime.this.session.lifecycleState();
                    if (state == SessionLifecycleState.CLOSING) {
                        BackendSessionRuntime.this.session.markClosed();
                    } else if (state == SessionLifecycleState.CONNECTED) {
                        BackendSessionRuntime.this.session.markFailed(
                                new IllegalStateException("backend connection closed unexpectedly")
                        );
                    }
                }
            }
        };
    }

    private void receive(final PacketEnvelope<P> packet) {
        Objects.requireNonNull(packet, "packet");
        if (!this.session.id().equals(packet.sessionId())) {
            throw new IllegalArgumentException("inbound packet belongs to a different session");
        }
        if (packet.direction() != PacketDirection.CLIENTBOUND) {
            throw new IllegalArgumentException("backend inbound packets must be clientbound");
        }
        this.packetEvents.publish(packet);
    }

    private void failConnect(final Throwable error, final CompletableFuture<Void> result) {
        this.session.markFailed(error);
        result.completeExceptionally(error);
    }

    private CompletionStage<Void> closeConnection(final BackendConnection<P> target) {
        final CompletionStage<Void> closing;
        try {
            closing = Objects.requireNonNull(target.close(), "connection returned a null close stage");
        } catch (final Throwable error) {
            this.session.markFailed(error);
            return CompletableFuture.failedFuture(error);
        }
        return closing.whenComplete((ignored, error) -> {
            synchronized (this) {
                if (error != null) {
                    this.session.markFailed(error);
                } else if (this.session.lifecycleState() == SessionLifecycleState.CLOSING) {
                    this.session.markClosed();
                }
                if (this.connection == target) {
                    this.connection = null;
                }
            }
        });
    }
}
