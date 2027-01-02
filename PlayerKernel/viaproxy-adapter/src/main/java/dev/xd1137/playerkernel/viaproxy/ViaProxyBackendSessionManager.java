package dev.xd1137.playerkernel.viaproxy;

import com.mojang.authlib.GameProfile;
import dev.xd1137.playerkernel.packet.PacketDirection;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.PacketEventDispatcher;
import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendEndpoint;
import dev.xd1137.playerkernel.session.BackendSession;
import dev.xd1137.playerkernel.session.BackendSessionHandle;
import dev.xd1137.playerkernel.session.BackendSessionRegistry;
import dev.xd1137.playerkernel.session.BackendSessionRuntime;
import dev.xd1137.playerkernel.session.SessionLifecycleState;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.concurrent.ScheduledFuture;
import net.raphimc.netminecraft.constants.ConnectionState;
import net.raphimc.netminecraft.constants.MCPipeline;
import net.raphimc.netminecraft.constants.IntendedState;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.netminecraft.packet.impl.configuration.C2SConfigCookieResponsePacket;
import net.raphimc.netminecraft.packet.impl.configuration.C2SConfigFinishConfigurationPacket;
import net.raphimc.netminecraft.packet.impl.configuration.C2SConfigKeepAlivePacket;
import net.raphimc.netminecraft.packet.impl.configuration.C2SConfigSelectKnownPacksPacket;
import net.raphimc.netminecraft.packet.impl.configuration.S2CConfigCookieRequestPacket;
import net.raphimc.netminecraft.packet.impl.configuration.S2CConfigDisconnectPacket;
import net.raphimc.netminecraft.packet.impl.configuration.S2CConfigFinishConfigurationPacket;
import net.raphimc.netminecraft.packet.impl.configuration.S2CConfigKeepAlivePacket;
import net.raphimc.netminecraft.packet.impl.configuration.S2CConfigSelectKnownPacksPacket;
import net.raphimc.netminecraft.packet.impl.handshaking.C2SHandshakingClientIntentionPacket;
import net.raphimc.netminecraft.packet.impl.login.C2SLoginAcknowledgedPacket;
import net.raphimc.netminecraft.packet.impl.login.C2SLoginHelloPacket;
import net.raphimc.netminecraft.packet.impl.login.S2CLoginCompressionPacket;
import net.raphimc.netminecraft.packet.impl.login.S2CLoginDisconnectPacket;
import net.raphimc.netminecraft.packet.impl.login.S2CLoginGameProfilePacket;
import net.raphimc.netminecraft.packet.impl.login.S2CLoginHelloPacket;
import net.raphimc.netminecraft.packet.impl.play.C2SPlayKeepAlivePacket;
import net.raphimc.netminecraft.packet.impl.play.S2CPlayKeepAlivePacket;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Creates and owns independent ViaProxy backend sessions.
 *
 * Sessions use a separate offline-mode identity. Online-mode encryption is deliberately
 * not emulated: servers requesting encryption cause that secondary session to close.
 */
public final class ViaProxyBackendSessionManager {
    private final BackendSessionRegistry<Packet> registry;
    private final Map<UUID, ManagedSession> managed = new ConcurrentHashMap<>();

    public ViaProxyBackendSessionManager(final BackendSessionRegistry<Packet> registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    public BackendSessionRegistry<Packet> registry() {
        return this.registry;
    }

    /**
     * Creates an independent offline-mode session against the backend of the supplied
     * primary ViaProxy connection. The returned object is available immediately so
     * callers can subscribe and install routes before starting I/O with connect(); observe
     * {@link ViaProxyBackendSession#ready()} for completion of TCP connect and initial LOGIN hello.
     */
    public ViaProxyBackendSession createOfflineSession(
            final ProxyConnection primary,
            final String playerName
    ) {
        Objects.requireNonNull(primary, "primary");
        final Channel primaryBackend = primary.getChannel();
        final SocketAddress remote = primaryBackend == null ? null : primaryBackend.remoteAddress();
        if (!(remote instanceof InetSocketAddress address)) {
            throw new IllegalStateException("primary ViaProxy backend address is unavailable");
        }
        return this.createOfflineSession(
                primary,
                new BackendEndpoint(address.getHostString(), address.getPort()),
                playerName
        );
    }

    /** Creates a session against an explicitly selected backend endpoint. */
    public ViaProxyBackendSession createOfflineSession(
            final ProxyConnection primary,
            final BackendEndpoint endpoint,
            final String playerName
    ) {
        return this.createOfflineSession(primary, endpoint, playerName, null);
    }

    /** Creates a secondary session using the protocol advertised by its actual target backend. */
    public ViaProxyBackendSession createOfflineSession(
            final ProxyConnection primary,
            final BackendEndpoint endpoint,
            final String playerName,
            final com.viaversion.viaversion.api.protocol.version.ProtocolVersion targetServerVersion
    ) {
        Objects.requireNonNull(primary, "primary");
        Objects.requireNonNull(endpoint, "endpoint");
        validatePlayerName(playerName);

        final Channel primaryBackend = primary.getChannel();
        final Channel clientChannel = primary.getC2P();
        if (clientChannel == null
                || primary.getClientVersion() == null
                || primary.getServerVersion() == null
                || !clientChannel.isActive()
                || primaryBackend == null
                || !primaryBackend.isActive()) {
            throw new IllegalStateException("primary ViaProxy connection metadata is unavailable or inactive");
        }

        final UUID offlineUuid = UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + playerName).getBytes(StandardCharsets.UTF_8)
        );
        final C2SLoginHelloPacket loginHello = new C2SLoginHelloPacket(playerName);
        loginHello.uuid = offlineUuid;
        final GameProfile loginProfile = new GameProfile(offlineUuid, playerName);

        final BackendSession session = new BackendSession(endpoint);
        final ViaProxyBackendTransport transport = new ViaProxyBackendTransport(
                primary, session.id(), loginProfile, loginHello, playerName
        );
        if (targetServerVersion != null) {
            transport.setTargetServerVersion(targetServerVersion);
        }
        final BackendSessionRuntime<Packet> runtime = new BackendSessionRuntime<>(session, transport);
        final BackendSessionHandle<Packet> handle = runtime.handle();
        final CompletableFuture<Void> ready = new CompletableFuture<>();
        final ViaProxyBackendSession publicSession = new ViaProxyBackendSession(handle, transport, this, ready);
        final ManagedSession managedSession = new ManagedSession(
                session, transport, runtime, publicSession, primary, loginHello, playerName, ready
        );
        if (this.managed.putIfAbsent(session.id(), managedSession) != null) {
            throw new IllegalStateException("generated duplicate backend session ID");
        }
        this.registry.register(handle);
        managedSession.subscription = handle.subscribe(envelope -> this.handleInbound(managedSession, envelope));
        PlayerKernelLog.session(
                session.id(), playerName, "CREATED",
                "endpoint=" + endpoint.host() + ":" + endpoint.port()
                        + " lifecycle=" + session.lifecycleState()
                        + " protocol=" + session.protocolState()
        );

        return publicSession;
    }

    /** Closes and unregisters one managed session. */
    public CompletionStage<Void> close(final UUID sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        final ManagedSession managedSession = this.managed.get(sessionId);
        return managedSession == null
                ? CompletableFuture.completedFuture(null)
                : this.close(managedSession, null);
    }

    /** Starts the secondary connection once and sends its LOGIN handshake/hello. */
    public CompletionStage<Void> connect(final UUID sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        final ManagedSession managedSession = this.managed.get(sessionId);
        if (managedSession == null || managedSession.terminating.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("backend session is not active"));
        }
        if (managedSession.connecting.compareAndSet(false, true)) {
            PlayerKernelLog.session(
                    managedSession.session.id(), managedSession.playerName, "CONNECTING",
                    "endpoint=" + managedSession.session.endpoint()
            );
            this.startConnect(managedSession);
        }
        return managedSession.ready;
    }

    /**
     * Registers lifecycle observations for a managed session. Used by the handoff
     * driver to follow real protocol progress and to learn why a target closed.
     */
    void observe(final UUID sessionId, final Consumer<ProtocolState> progress, final Consumer<Throwable> closed) {
        Objects.requireNonNull(progress, "progress");
        Objects.requireNonNull(closed, "closed");
        final ManagedSession target = this.managed.get(sessionId);
        if (target == null) {
            throw new IllegalStateException("backend session is not active");
        }
        target.protocolObserver = progress;
        target.closeObserver = closed;
    }

    private void startConnect(final ManagedSession managedSession) {
        final BackendSession session = managedSession.session;
        final ViaProxyBackendTransport transport = managedSession.transport;
        final BackendSessionRuntime<Packet> runtime = managedSession.runtime;
        final ProxyConnection primary = managedSession.primary;
        final BackendEndpoint endpoint = session.endpoint();
        final C2SLoginHelloPacket loginHello = managedSession.loginHello;
        runtime.connect().whenComplete((ignored, connectError) -> {
            if (connectError != null) {
                managedSession.ready.completeExceptionally(connectError);
                this.close(managedSession, connectError);
                return;
            }

            if (managedSession.terminating.get()) {
                managedSession.ready.completeExceptionally(new java.util.concurrent.CancellationException("session closed while connecting"));
                this.close(managedSession, null);
                return;
            }

            PlayerKernelLog.lifecycle(
                    session.id(), managedSession.playerName, "TCP_CONNECTED",
                    "lifecycle=" + session.lifecycleState()
            );
            final Channel secondary = transport.secondaryChannel();
            if (secondary == null || !secondary.isActive()) {
                final IllegalStateException error =
                        new IllegalStateException("secondary backend channel became inactive after connect");
                managedSession.ready.completeExceptionally(error);
                this.close(managedSession, error);
                return;
            }
            secondary.closeFuture().addListener(future -> {
                if (session.lifecycleState() == SessionLifecycleState.CONNECTED) {
                    this.close(managedSession,
                            new IllegalStateException("secondary backend closed unexpectedly"));
                } else {
                    this.close(managedSession, null);
                }
            });
            secondary.eventLoop().schedule(() -> {
                if (session.lifecycleState() == SessionLifecycleState.CONNECTED
                        && session.protocolState() != ProtocolState.PLAY) {
                    this.close(managedSession, new java.util.concurrent.TimeoutException(
                            "secondary LOGIN/CONFIGURATION did not reach PLAY within 30 seconds"));
                }
            }, 30, TimeUnit.SECONDS);

            String handshakeHost = endpoint.host();
            int handshakePort = endpoint.port();
            if (!ViaProxy.getConfig().getProxy().shouldRewriteHandshakePacket()
                    && primary.getClientHandshakeAddress() != null) {
                handshakeHost = primary.getClientHandshakeAddress().getHost();
                handshakePort = primary.getClientHandshakeAddress().getPort();
            }
            final C2SHandshakingClientIntentionPacket handshake =
                    new C2SHandshakingClientIntentionPacket(
                            primary.getClientVersion().getOriginalVersion(),
                            handshakeHost,
                            handshakePort,
                            IntendedState.LOGIN
                    );
            runtime.send(transport.envelope(PacketDirection.SERVERBOUND, handshake))
                    .thenRun(() -> this.advanceProtocol(managedSession, ProtocolState.LOGIN, "HANDSHAKE_SENT"))
                    .thenCompose(nothing -> runtime.send(
                            transport.envelope(PacketDirection.SERVERBOUND, loginHello)))
                    .whenComplete((nothing, sendError) -> {
                        if (sendError != null) {
                            managedSession.ready.completeExceptionally(sendError);
                            this.close(managedSession, sendError);
                        } else {
                            PlayerKernelLog.session(
                                    session.id(), managedSession.playerName, "LOGIN_HELLO_SENT",
                                    "protocol=" + session.protocolState()
                            );
                            managedSession.ready.complete(null);
                        }
                    });
        });

    }
    /**
     * Adds an opt-in route from the primary client's serverbound PLAY packets to one
     * secondary session. Packets continue to the primary backend as usual; a serialized
     * copy is sent to the secondary connection to avoid sharing mutable Packet instances
     * across Netty event loops.
     */
    public PacketRoutingSubscription routePrimaryPackets(
            final UUID sessionId,
            final Predicate<Packet> filter,
            final Consumer<Throwable> errorHandler
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(filter, "filter");
        Objects.requireNonNull(errorHandler, "errorHandler");
        final ManagedSession target = this.managed.get(sessionId);
        if (target == null || target.terminating.get()) {
            throw new IllegalStateException("backend session is not active");
        }
        final Channel primaryBackend = target.primary.getChannel();
        if (primaryBackend == null || !primaryBackend.isOpen()) {
            throw new IllegalStateException("primary backend channel is not open");
        }

        final String handlerName = "playerkernel-route-" + UUID.randomUUID();
        final ChannelOutboundHandlerAdapter packetTap = new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(
                    final ChannelHandlerContext context,
                    final Object message,
                    final ChannelPromise promise
            ) throws Exception {
                if (message instanceof Packet packet
                        && !(packet instanceof C2SPlayKeepAlivePacket)
                        && !target.terminating.get()
                        && target.session.lifecycleState() == SessionLifecycleState.CONNECTED
                        && target.session.protocolState() == ProtocolState.PLAY
                        && target.primary.getP2sConnectionState() == ConnectionState.PLAY) {
                    try {
                        if (filter.test(packet)) {
                            final PacketEnvelope<Packet> encoded =
                                    target.transport.envelope(PacketDirection.SERVERBOUND, packet);
                            target.routeMatched.increment();
                            if (PlayerKernelLog.packetTraceEnabled()) {
                                PlayerKernelLog.route(
                                        target.session.id(), target.playerName, "MATCHED",
                                        "packet=" + packet.getClass().getSimpleName()
                                                + " packetId=" + encoded.packetId()
                                );
                            }
                            final PacketEnvelope<Packet> isolated = new PacketEnvelope<>(
                                    target.session.id(), PacketDirection.SERVERBOUND,
                                    encoded.protocolState(), encoded.protocolVersion(), encoded.packetId(),
                                    encoded.packetType().orElse(null), null, encoded.payload()
                            );
                            target.runtime.send(isolated).whenComplete((ignored, error) -> {
                                if (error != null) {
                                    target.routeFailed.increment();
                                    if (PlayerKernelLog.packetTraceEnabled()) {
                                        PlayerKernelLog.route(
                                                target.session.id(), target.playerName, "SEND_FAILED",
                                                "packet=" + packet.getClass().getSimpleName()
                                                        + " error=" + error
                                        );
                                    }
                                    reportRouteError(errorHandler, error);
                                } else {
                                    target.routeSent.increment();
                                    if (PlayerKernelLog.packetTraceEnabled()) {
                                        PlayerKernelLog.route(
                                                target.session.id(), target.playerName, "SENT",
                                                "packet=" + packet.getClass().getSimpleName()
                                        );
                                    }
                                }
                            });
                        }
                    } catch (final Throwable error) {
                        target.routeFailed.increment();
                        if (PlayerKernelLog.packetTraceEnabled()) {
                            PlayerKernelLog.route(
                                    target.session.id(), target.playerName, "ROUTE_FAILED",
                                    "packet=" + packet.getClass().getSimpleName() + " error=" + error
                            );
                        }
                        reportRouteError(errorHandler, error);
                    }
                }
                context.write(message, promise);
            }
        };
        final AtomicReference<PacketRoutingSubscription> self = new AtomicReference<>();
        final PacketRoutingSubscription subscription = new PacketRoutingSubscription(() -> {
            try {
                if (primaryBackend.eventLoop().inEventLoop()) {
                    primaryBackend.pipeline().remove(handlerName);
                } else {
                    primaryBackend.eventLoop().execute(() -> { if (primaryBackend.pipeline().context(handlerName) != null) primaryBackend.pipeline().remove(handlerName); });
                }
            } catch (final RuntimeException ignored) {
                // The primary event loop may already be shutting down.
            }
            target.routes.remove(self.get());
            if (target.routes.isEmpty()) {
                final ScheduledFuture<?> statsTask = target.routeStatsTask;
                if (statsTask != null) {
                    statsTask.cancel(false);
                    target.routeStatsTask = null;
                    this.logRouteStats(target);
                }
                PlayerKernelLog.route(
                        target.session.id(), target.playerName, "REMOVED", "active-routes=0"
                );
            }
        });
        self.set(subscription);
        target.routes.add(subscription);
        if (target.terminating.get()) {
            subscription.close();
            throw new IllegalStateException("backend session began closing while route was being registered");
        }
        try {
            final Runnable register = () -> {
                if (subscription.isClosed()) {
                    return;
                }
                if (!primaryBackend.isOpen() || target.terminating.get()) {
                    subscription.close();
                    return;
                }
                if (primaryBackend.pipeline().context(MCPipeline.HANDLER_HANDLER_NAME) == null) {
                    subscription.close();
                    reportRouteError(errorHandler,
                            new IllegalStateException("ViaProxy primary packet handler is not installed"));
                    return;
                }
                primaryBackend.pipeline().addBefore(MCPipeline.HANDLER_HANDLER_NAME, handlerName, packetTap);
                if (target.routeStatsTask == null) {
                    target.routeStatsTask = primaryBackend.eventLoop().scheduleAtFixedRate(
                            () -> this.logRouteStats(target), 30, 30, TimeUnit.SECONDS
                    );
                }
                PlayerKernelLog.route(
                        target.session.id(), target.playerName, "INSTALLED",
                        "source=primary-serverbound phase=PLAY trace=" + PlayerKernelLog.packetTraceEnabled()
                                + " active-routes=" + target.routes.size()
                );
            };
            if (primaryBackend.eventLoop().inEventLoop()) {
                register.run();
            } else {
                primaryBackend.eventLoop().execute(register);
            }
        } catch (final RuntimeException error) {
            subscription.close();
            throw error;
        }
        return subscription;
    }

    private void logRouteStats(final ManagedSession managedSession) {
        final long matched = managedSession.routeMatched.sum();
        final long sent = managedSession.routeSent.sum();
        final long failed = managedSession.routeFailed.sum();
        if (matched == 0 && failed == 0) {
            return;
        }
        PlayerKernelLog.route(
                managedSession.session.id(), managedSession.playerName, "STATS",
                String.format(
                        java.util.Locale.ROOT,
                        "matched=%d sent=%d failed=%d pending=%d",
                        matched, sent, failed, Math.max(0L, matched - sent - failed)
                )
        );
    }

    private void advanceProtocol(
            final ManagedSession managedSession,
            final ProtocolState next,
            final String event
    ) {
        final ProtocolState previous = managedSession.session.protocolState();
        managedSession.session.advanceProtocolState(next);
        final ProtocolState current = managedSession.session.protocolState();
        if (previous != current) {
            PlayerKernelLog.session(
                    managedSession.session.id(), managedSession.playerName, event,
                    "protocol=" + previous + " -> " + current
            );
            final Consumer<ProtocolState> observer = managedSession.protocolObserver;
            if (observer != null) {
                try {
                    observer.accept(current);
                } catch (final Throwable error) {
                    error.printStackTrace();
                }
            }
        }
    }

    private static void reportRouteError(
            final Consumer<Throwable> errorHandler,
            final Throwable error
    ) {
        try {
            errorHandler.accept(error);
        } catch (final Throwable reportingError) {
            reportingError.printStackTrace();
        }
    }

    public CompletionStage<Void> closeAll() {
        final CompletableFuture<?>[] closes = this.managed.values().stream()
                .map(session -> this.close(session, null))
                .map(CompletionStage::toCompletableFuture)
                .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(closes);
    }

    private void handleInbound(final ManagedSession managedSession, final PacketEnvelope<Packet> envelope) {
        final Packet packet = envelope.decodedPacket().orElse(null);
        if (packet == null) {
            return;
        }
        if (PlayerKernelLog.packetTraceEnabled()) {
            PlayerKernelLog.session(
                    managedSession.session.id(), managedSession.playerName, "INBOUND",
                    "direction=" + envelope.direction()
                            + " protocol=" + envelope.protocolState()
                            + " packet=" + packet.getClass().getSimpleName()
                            + " packetId=" + envelope.packetId()
            );
        }
        if (packet instanceof S2CLoginCompressionPacket compression) {
            final Channel channel = managedSession.transport.secondaryChannel();
            if (channel != null) {
                channel.attr(net.raphimc.netminecraft.constants.MCPipeline.COMPRESSION_THRESHOLD_ATTRIBUTE_KEY)
                        .set(compression.compressionThreshold);
            }
        } else if (packet instanceof S2CLoginHelloPacket encryptionRequest) {
            this.close(managedSession, new IllegalStateException(
                    "backend requires online authentication (serverId=" + encryptionRequest.serverId + ")"));
        } else if (packet instanceof S2CLoginDisconnectPacket disconnect) {
            this.close(managedSession, new IllegalStateException("backend rejected LOGIN: " + disconnect.reason));
        } else if (packet instanceof S2CLoginGameProfilePacket) {
            if (envelope.protocolVersion() < 764) {
                try {
                    managedSession.transport.advanceLegacyLoginToPlay();
                    this.advanceProtocol(managedSession, ProtocolState.PLAY, "LOGIN_SUCCESS");
                } catch (final Throwable error) {
                    this.close(managedSession, error);
                }
            } else {
                this.send(managedSession, new C2SLoginAcknowledgedPacket(), () ->
                        this.advanceProtocol(managedSession, ProtocolState.CONFIGURATION, "LOGIN_SUCCESS"));
            }
        } else if (packet instanceof S2CConfigSelectKnownPacksPacket) {
            this.send(managedSession, new C2SConfigSelectKnownPacksPacket(List.of()), null);
        } else if (packet instanceof S2CConfigCookieRequestPacket cookie) {
            this.send(managedSession, new C2SConfigCookieResponsePacket(cookie.key, null), null);
        } else if (packet instanceof S2CConfigKeepAlivePacket keepAlive) {
            this.send(managedSession, new C2SConfigKeepAlivePacket(keepAlive.id), null);
        } else if (packet instanceof S2CConfigDisconnectPacket disconnect) {
            this.close(managedSession,
                    new IllegalStateException("backend rejected CONFIGURATION: " + disconnect.reason));
        } else if (packet instanceof S2CConfigFinishConfigurationPacket) {
            this.send(managedSession, new C2SConfigFinishConfigurationPacket(), () ->
                    this.advanceProtocol(managedSession, ProtocolState.PLAY, "CONFIG_FINISHED"));
        } else if (packet instanceof S2CPlayKeepAlivePacket keepAlive) {
            this.send(managedSession, new C2SPlayKeepAlivePacket(keepAlive.id), null);
        }
    }

    private void send(final ManagedSession managedSession, final Packet packet, final Runnable afterSend) {
        final CompletionStage<Void> sending;
        try {
            sending = managedSession.publicSession.send(packet);
        } catch (final Throwable error) {
            this.close(managedSession, error);
            return;
        }
        sending.whenComplete((ignored, error) -> {
            if (error != null) {
                this.close(managedSession, error);
            } else if (afterSend != null
                    && managedSession.session.lifecycleState() == SessionLifecycleState.CONNECTED) {
                try {
                    afterSend.run();
                } catch (final Throwable stateError) {
                    this.close(managedSession, stateError);
                }
            }
        });
    }

    private CompletionStage<Void> close(final ManagedSession managedSession, final Throwable cause) {
        if (!managedSession.terminating.compareAndSet(false, true)) {
            return managedSession.closeFuture;
        }
        PlayerKernelLog.lifecycle(
                managedSession.session.id(), managedSession.playerName, "CLOSING",
                "lifecycle=" + managedSession.session.lifecycleState()
                        + (cause == null ? "" : " cause=" + cause)
        );
        final Consumer<Throwable> observer = managedSession.closeObserver;
        if (observer != null) {
            try {
                observer.accept(cause);
            } catch (final Throwable error) {
                error.printStackTrace();
            }
        }
        if (managedSession.routeStatsTask != null) {
            managedSession.routeStatsTask.cancel(false);
            this.logRouteStats(managedSession);
        }
        if (managedSession.subscription != null) {
            managedSession.subscription.close();
        }
        managedSession.routes.forEach(PacketRoutingSubscription::close);
        managedSession.routes.clear();
        if (cause != null) {
            managedSession.session.markFailed(cause);
        }
        if (!managedSession.connecting.get()) {
            managedSession.ready.completeExceptionally(cause != null
                    ? cause
                    : new java.util.concurrent.CancellationException("session closed before connect"));
        }
        final CompletionStage<Void> closing = managedSession.runtime.closeAsync();
        closing.whenComplete((ignored, error) -> {
            this.managed.remove(managedSession.session.id(), managedSession);
            this.registry.remove(managedSession.session.id(), managedSession.publicSession.handle());
            if (error != null) {
                PlayerKernelLog.lifecycle(
                        managedSession.session.id(), managedSession.playerName, "CLOSE_FAILED",
                        "error=" + error
                );
                managedSession.closeFuture.completeExceptionally(error);
            } else {
                PlayerKernelLog.lifecycle(
                        managedSession.session.id(), managedSession.playerName, "CLOSED",
                        "lifecycle=" + managedSession.session.lifecycleState()
                );
                managedSession.closeFuture.complete(null);
            }
        });
        return managedSession.closeFuture;
    }

    private static void validatePlayerName(final String playerName) {
        Objects.requireNonNull(playerName, "playerName");
        if (!playerName.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IllegalArgumentException("offline player name must contain 1-16 ASCII letters, digits or underscores");
        }
    }

    private static final class ManagedSession {
        private final BackendSession session;
        private final ViaProxyBackendTransport transport;
        private final BackendSessionRuntime<Packet> runtime;
        private final ViaProxyBackendSession publicSession;
        @SuppressWarnings("unused")
        private final ProxyConnection primary;
        private final AtomicBoolean terminating = new AtomicBoolean();
        private final AtomicBoolean connecting = new AtomicBoolean();
        private final CompletableFuture<Void> ready;
        private final C2SLoginHelloPacket loginHello;
        private final String playerName;
        private final LongAdder routeMatched = new LongAdder();
        private final LongAdder routeSent = new LongAdder();
        private final LongAdder routeFailed = new LongAdder();
        private volatile ScheduledFuture<?> routeStatsTask;
        private final java.util.concurrent.CopyOnWriteArrayList<PacketRoutingSubscription> routes =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
        private PacketEventDispatcher.Subscription subscription;
        private volatile Consumer<ProtocolState> protocolObserver;
        private volatile Consumer<Throwable> closeObserver;

        private ManagedSession(
                final BackendSession session,
                final ViaProxyBackendTransport transport,
                final BackendSessionRuntime<Packet> runtime,
                final ViaProxyBackendSession publicSession,
                final ProxyConnection primary,
                final C2SLoginHelloPacket loginHello,
                final String playerName,
                final CompletableFuture<Void> ready
        ) {
            this.session = session;
            this.transport = transport;
            this.runtime = runtime;
            this.publicSession = publicSession;
            this.primary = primary;
            this.loginHello = loginHello;
            this.playerName = playerName;
            this.ready = ready;
        }
    }
}
