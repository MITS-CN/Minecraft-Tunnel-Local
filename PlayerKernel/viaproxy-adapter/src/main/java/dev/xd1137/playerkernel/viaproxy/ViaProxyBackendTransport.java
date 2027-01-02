package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.packet.PacketDirection;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendEndpoint;
import dev.xd1137.playerkernel.transport.BackendConnection;
import dev.xd1137.playerkernel.transport.BackendTransport;
import dev.xd1137.playerkernel.transport.PacketReceiver;
import com.mojang.authlib.GameProfile;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import net.raphimc.netminecraft.constants.ConnectionState;
import net.raphimc.netminecraft.constants.IntendedState;
import net.raphimc.netminecraft.constants.MCPipeline;
import net.raphimc.netminecraft.constants.MCPackets;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.netminecraft.packet.UnknownPacket;
import net.raphimc.netminecraft.packet.impl.configuration.C2SConfigFinishConfigurationPacket;
import net.raphimc.netminecraft.packet.impl.login.C2SLoginHelloPacket;
import net.raphimc.netminecraft.packet.impl.handshaking.C2SHandshakingClientIntentionPacket;
import net.raphimc.netminecraft.packet.impl.login.C2SLoginAcknowledgedPacket;
import net.raphimc.netminecraft.packet.registry.PacketRegistry;
import net.raphimc.viaproxy.proxy.proxy2server.Proxy2ServerChannelInitializer;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ViaProxy adapter that creates a second ProxyConnection and backend channel
 * while leaving the primary client-channel session attribute untouched.
 */
public final class ViaProxyBackendTransport implements BackendTransport<Packet> {
    private static final Field CLIENT_VERSION_FIELD = findClientVersionField();

    private final ProxyConnection primary;
    private final UUID sessionId;
    private final Executor connectExecutor;
    private final GameProfile loginProfile;
    private final C2SLoginHelloPacket loginHello;
    private final String playerName;
    private final AtomicReference<ProxyConnection> secondary = new AtomicReference<>();
    private volatile InboundObserver handoffObserver = InboundObserver.NOOP;
    /** Protocol advertised by this transport's actual target; null retains the legacy primary fallback. */
    private volatile ProtocolVersion targetServerVersion;

    public ViaProxyBackendTransport(final ProxyConnection primary, final UUID sessionId) {
        this(primary, sessionId, null, null, ForkJoinPool.commonPool());
    }

    public ViaProxyBackendTransport(
            final ProxyConnection primary,
            final UUID sessionId,
            final Executor connectExecutor
    ) {
        this(primary, sessionId, null, null, connectExecutor);
    }

    public ViaProxyBackendTransport(
            final ProxyConnection primary,
            final UUID sessionId,
            final GameProfile loginProfile,
            final C2SLoginHelloPacket loginHello
    ) {
        this(primary, sessionId, loginProfile, loginHello, ForkJoinPool.commonPool());
    }

    public ViaProxyBackendTransport(
            final ProxyConnection primary,
            final UUID sessionId,
            final GameProfile loginProfile,
            final C2SLoginHelloPacket loginHello,
            final Executor connectExecutor
    ) {
        this(primary, sessionId, loginProfile, loginHello, connectExecutor, "-");
    }

    public ViaProxyBackendTransport(
            final ProxyConnection primary,
            final UUID sessionId,
            final GameProfile loginProfile,
            final C2SLoginHelloPacket loginHello,
            final String playerName
    ) {
        this(primary, sessionId, loginProfile, loginHello, ForkJoinPool.commonPool(), playerName);
    }

    public ViaProxyBackendTransport(
            final ProxyConnection primary,
            final UUID sessionId,
            final GameProfile loginProfile,
            final C2SLoginHelloPacket loginHello,
            final Executor connectExecutor,
            final String playerName
    ) {
        this.primary = Objects.requireNonNull(primary, "primary");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if ((loginProfile == null) != (loginHello == null)) {
            throw new IllegalArgumentException("loginProfile and loginHello must either both be set or both be null");
        }
        this.loginProfile = loginProfile;
        this.loginHello = loginHello;
        this.connectExecutor = Objects.requireNonNull(connectExecutor, "connectExecutor");
        this.playerName = Objects.requireNonNull(playerName, "playerName");
    }

    @Override
    public CompletionStage<BackendConnection<Packet>> connect(
            final BackendEndpoint endpoint,
            final PacketReceiver<Packet> inboundPacketReceiver
    ) {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(inboundPacketReceiver, "inboundPacketReceiver");

        final CompletableFuture<BackendConnection<Packet>> result = new CompletableFuture<>();
        try {
            this.connectExecutor.execute(() -> this.startConnect(endpoint, inboundPacketReceiver, result));
        } catch (final Throwable error) {
            result.completeExceptionally(error);
        }
        return result;
    }

    /** Builds an envelope using the secondary channel's current protocol registry. */
    public PacketEnvelope<Packet> envelope(
            final PacketDirection direction,
            final Packet packet
    ) {
        final ProxyConnection connection = this.secondary.get();
        if (connection == null || connection.getChannel() == null) {
            throw new IllegalStateException("secondary ViaProxy connection is not initialized");
        }
        return ViaProxyPacketEnvelopeFactory.create(
                this.sessionId, direction, connection.getChannel(), packet
        );
    }

    public ProxyConnection secondaryConnection() {
        return this.secondary.get();
    }

    public Channel secondaryChannel() {
        final ProxyConnection connection = this.secondary.get();
        return connection == null ? null : connection.getChannel();
    }

    /**
     * Installs the single handoff observer for this secondary channel. The observer
     * runs on the secondary event loop after the normal session runtime has seen the
     * packet. Only the adapter's handoff driver uses this hook.
     */
    void setHandoffObserver(final InboundObserver observer) {
        this.handoffObserver = Objects.requireNonNull(observer, "observer");
    }

    void setTargetServerVersion(final ProtocolVersion targetServerVersion) {
        this.targetServerVersion = Objects.requireNonNull(targetServerVersion, "targetServerVersion");
    }

    interface InboundObserver {
        InboundObserver NOOP = new InboundObserver() { };

        default void onPacket(final PacketEnvelope<Packet> envelope) { }

        default void onClosed() { }

        default void onFailure(final Throwable cause) { }

        /** The primary client channel has gone away and is about to close this secondary. */
        default void onPrimaryClientLost() { }

        /** The original primary backend has gone away and is about to close this secondary. */
        default void onPrimaryBackendLost() { }
    }

    /** Advances the translated client-side registry after a legacy LOGIN success (protocols before 764). */
    public void advanceLegacyLoginToPlay() {
        final ProxyConnection connection = this.secondary.get();
        if (connection == null || connection.getChannel() == null) {
            throw new IllegalStateException("secondary ViaProxy connection is not initialized");
        }
        final PacketRegistry registry = connection.getChannel()
                .attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).get();
        if (registry == null) {
            throw new IllegalStateException("secondary packet registry is not initialized");
        }
        if (registry.getProtocolVersion() >= 764
                || registry.getConnectionState() != ConnectionState.LOGIN) {
            throw new IllegalStateException("legacy LOGIN transition is not valid for protocol "
                    + registry.getProtocolVersion() + " in state " + registry.getConnectionState());
        }
        // Legacy LOGIN has no acknowledgement/configuration round trip.  Mirror
        // ViaProxy's LoginPacketHandler for the primary connection: both the
        // client-side encoder registry and the backend registry must enter PLAY
        // before any held PLAY packet is written to the real client.
        connection.setC2pConnectionState(ConnectionState.PLAY);
        connection.setP2sConnectionState(ConnectionState.PLAY);
    }

    private void startConnect(
            final BackendEndpoint endpoint,
            final PacketReceiver<Packet> receiver,
            final CompletableFuture<BackendConnection<Packet>> result
    ) {
        try {
            final Channel clientChannel = Objects.requireNonNull(
                    this.primary.getC2P(), "primary client channel is unavailable"
            );
            if (!clientChannel.isOpen() || !clientChannel.isActive()) {
                throw new IllegalStateException("primary client channel is not active");
            }
            // Capture the backend that owned this secondary session at creation time.
            // A successful handoff replaces primary.channelFuture with the target channel;
            // closing the retired backend must not close the newly promoted secondary.
            final Channel primaryBackendAtConnect = this.primary.getChannel();
            if (primaryBackendAtConnect == null || !primaryBackendAtConnect.isOpen()) {
                throw new IllegalStateException("primary backend channel is not open");
            }
            if (this.primary.getClientVersion() == null || this.primary.getServerVersion() == null) {
                throw new IllegalStateException("primary protocol metadata is incomplete");
            }
            if (ProxyConnection.fromChannel(clientChannel) != this.primary) {
                throw new IllegalStateException("primary session attribute changed before secondary connect");
            }

            final ProxyConnection created = new ProxyConnection(
                    new Proxy2ServerChannelInitializer(() -> new SimpleChannelInboundHandler<Packet>() {
                        @Override
                        public void channelActive(final ChannelHandlerContext context) throws Exception {
                            registerSecondaryPlayDecoders(context.channel());
                            super.channelActive(context);
                        }

                        @Override
                        protected void channelRead0(final ChannelHandlerContext context, final Packet packet) {
                            final PacketEnvelope<Packet> envelope = ViaProxyPacketEnvelopeFactory.create(
                                    ViaProxyBackendTransport.this.sessionId,
                                    PacketDirection.CLIENTBOUND,
                                    context.channel(),
                                    packet
                            );
                            PlayerKernelLog.inboundPacket(envelope, ViaProxyBackendTransport.this.playerName);
                            receiver.receive(envelope);
                            ViaProxyBackendTransport.this.handoffObserver.onPacket(envelope);
                        }

                        @Override
                        public void channelInactive(final ChannelHandlerContext context) throws Exception {
                            receiver.onClosed();
                            ViaProxyBackendTransport.this.handoffObserver.onClosed();
                            super.channelInactive(context);
                        }

                        @Override
                        public void exceptionCaught(
                                final ChannelHandlerContext context,
                                final Throwable cause
                        ) {
                            receiver.onFailure(cause);
                            ViaProxyBackendTransport.this.handoffObserver.onFailure(cause);
                            context.close();
                        }
                    }),
                    clientChannel
            );

            if (!this.secondary.compareAndSet(null, created)) {
                throw new IllegalStateException("this ViaProxy transport has already been used");
            }

            // setClientVersion() also mutates the shared client channel's registry.
            // The probe established that only the secondary private field may be set.
            CLIENT_VERSION_FIELD.set(created, this.primary.getClientVersion());
            if (this.loginProfile != null) {
                created.setLoginHelloPacket(this.loginHello);
                created.setGameProfile(this.loginProfile);
            }

            final ChannelFuture connectFuture = created.connectToServer(
                    new InetSocketAddress(endpoint.host(), endpoint.port()),
                    this.targetServerVersion == null ? this.primary.getServerVersion() : this.targetServerVersion
            );

            clientChannel.closeFuture().addListener(ignored -> {
                ViaProxyBackendTransport.this.handoffObserver.onPrimaryClientLost();
                closeSecondary(created);
            });
            primaryBackendAtConnect.closeFuture().addListener(ignored -> {
                // Ordinary mirrored/secondary sessions belong to the original primary
                // backend and must close with it. During handoff, however, the primary
                // ProxyConnection is rebound to the target before this old channel closes.
                // In that case the secondary is now the live backend and must survive.
                if (this.primary.getChannel() == primaryBackendAtConnect) {
                    ViaProxyBackendTransport.this.handoffObserver.onPrimaryBackendLost();
                    closeSecondary(created);
                }
            });

            connectFuture.addListener((ChannelFutureListener) future -> {
                if (!future.isSuccess()) {
                    closeSecondary(created);
                    receiver.onFailure(future.cause());
                    result.completeExceptionally(future.cause());
                    return;
                }

                if (!future.channel().isActive()) {
                    final IllegalStateException error = new IllegalStateException(
                            "secondary backend channel closed before connect completion"
                    );
                    closeSecondary(created);
                    receiver.onFailure(error);
                    result.completeExceptionally(error);
                    return;
                }

                if (ProxyConnection.fromChannel(clientChannel) != this.primary) {
                    final IllegalStateException error = new IllegalStateException(
                            "primary session attribute changed during secondary connect"
                    );
                    future.channel().close();
                    receiver.onFailure(error);
                    result.completeExceptionally(error);
                    return;
                }

                result.complete(new ViaProxyBackendConnection(created, this.sessionId, receiver));
            });
        } catch (final Throwable error) {
            final ProxyConnection created = this.secondary.get();
            if (created != null) {
                closeSecondary(created);
            }
            receiver.onFailure(error);
            result.completeExceptionally(error);
        }
    }


    /**
     * NetMinecraft maps these protocol 777 packet IDs but its default registry
     * does not install their decoders. Keep these additions isolated to the
     * secondary connection; never mutate the primary client's registry.
     */
    private static void registerSecondaryPlayDecoders(final Channel channel) {
        try {
            final PacketRegistry registry = channel.attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).get();
            if (registry == null) {
                throw new IllegalStateException("secondary packet registry is unavailable during channelActive");
            }
            if (registry.getProtocolVersion() != 777) {
                PlayerKernelLog.plugin(
                        "DECODER_DEFAULT",
                        "protocol=" + registry.getProtocolVersion() + " source=runtime-registry"
                );
                return;
            }
            final Class<?> registryImpl = Class.forName(
                    "net.raphimc.netminecraft.packet.registry.PacketRegistryImpl"
            );
            final java.lang.reflect.Method register = registryImpl.getDeclaredMethod(
                    "registerPacket", MCPackets.class, Supplier.class
            );
            register.setAccessible(true);
            register.invoke(registry, MCPackets.S2C_LOGIN, (Supplier<Packet>) S2CLoginPlayPacket::new);
            register.invoke(registry, MCPackets.S2C_MOVE_ENTITY_ROT,
                    (Supplier<Packet>) S2CPlayMoveEntityRotPacket::new);
            register.invoke(registry, MCPackets.S2C_ROTATE_HEAD,
                    (Supplier<Packet>) S2CPlayRotateHeadPacket::new);
            register.invoke(registry, MCPackets.S2C_FORGET_LEVEL_CHUNK,
                    (Supplier<Packet>) S2CPlayForgetLevelChunkPacket::new);
            PlayerKernelLog.plugin(
                    "DECODER_REGISTERED",
                    "protocol=777 packets=S2C_LOGIN,S2C_MOVE_ENTITY_ROT,S2C_ROTATE_HEAD,S2C_FORGET_LEVEL_CHUNK scope=secondary-only"
            );
        } catch (final Throwable error) {
            throw new IllegalStateException("failed to install protocol 777 secondary packet decoders", error);
        }
    }

    private static void closeSecondary(final ProxyConnection connection) {
        final Channel channel = connection.getChannel();
        if (channel != null && channel.isOpen()) {
            channel.close();
        }
    }

    private static Field findClientVersionField() {
        try {
            final Field field = ProxyConnection.class.getDeclaredField("clientVersion");
            field.setAccessible(true);
            return field;
        } catch (final ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static final class ViaProxyBackendConnection implements BackendConnection<Packet> {
        private final ProxyConnection proxyConnection;
        private final UUID sessionId;
        private final PacketReceiver<Packet> receiver;
        private final AtomicReference<CompletableFuture<Void>> closeFuture = new AtomicReference<>();

        private ViaProxyBackendConnection(
                final ProxyConnection proxyConnection,
                final UUID sessionId,
                final PacketReceiver<Packet> receiver
        ) {
            this.proxyConnection = proxyConnection;
            this.sessionId = sessionId;
            this.receiver = receiver;
        }

        @Override
        public CompletionStage<Void> send(final PacketEnvelope<Packet> envelope) {
            Objects.requireNonNull(envelope, "envelope");
            if (!this.sessionId.equals(envelope.sessionId())) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("packet belongs to a different session")
                );
            }
            if (envelope.direction() != PacketDirection.SERVERBOUND) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("only serverbound packets can be sent to ViaProxy backend")
                );
            }

            final Channel channel = this.proxyConnection.getChannel();
            if (channel == null || !channel.isActive()) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("secondary ViaProxy backend channel is not active")
                );
            }

            final PacketRegistry registry = channel.attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).get();
            if (registry == null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("secondary packet registry is not initialized")
                );
            }
            if (registry.getProtocolVersion() != envelope.protocolVersion()
                    || !ProtocolState.valueOf(registry.getConnectionState().name()).equals(envelope.protocolState())) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("packet envelope protocol metadata does not match secondary registry")
                );
            }

            final Packet packet = envelope.decodedPacket().orElseGet(
                    () -> new UnknownPacket(envelope.packetId(), envelope.payload())
            );
            final CompletableFuture<Void> result = new CompletableFuture<>();
            channel.writeAndFlush(packet).addListener((ChannelFutureListener) future -> {
                if (!future.isSuccess()) {
                    this.receiver.onFailure(future.cause());
                    result.completeExceptionally(future.cause());
                    return;
                }

                try {
                    this.advanceViaRegistryAfterSend(packet);
                    result.complete(null);
                } catch (final Throwable error) {
                    this.receiver.onFailure(error);
                    result.completeExceptionally(error);
                }
            });
            return result;
        }

        @Override
        public CompletionStage<Void> close() {
            final CompletableFuture<Void> existing = this.closeFuture.get();
            if (existing != null) {
                return existing;
            }
            final CompletableFuture<Void> created = new CompletableFuture<>();
            if (!this.closeFuture.compareAndSet(null, created)) {
                return this.closeFuture.get();
            }

            final Channel channel = this.proxyConnection.getChannel();
            if (channel == null || !channel.isOpen()) {
                created.complete(null);
                return created;
            }
            channel.close().addListener((ChannelFutureListener) future -> {
                if (future.isSuccess()) {
                    created.complete(null);
                } else {
                    created.completeExceptionally(future.cause());
                }
            });
            return created;
        }

        @Override
        public boolean isOpen() {
            final Channel channel = this.proxyConnection.getChannel();
            return channel != null && channel.isOpen();
        }

        private void advanceViaRegistryAfterSend(final Packet packet) {
            if (packet instanceof C2SHandshakingClientIntentionPacket intention) {
                this.proxyConnection.setP2sConnectionState(intention.intendedState.getConnectionState());
            } else if (packet instanceof C2SLoginAcknowledgedPacket) {
                this.proxyConnection.setP2sConnectionState(ConnectionState.CONFIGURATION);
            } else if (packet instanceof C2SConfigFinishConfigurationPacket) {
                this.proxyConnection.setP2sConnectionState(ConnectionState.PLAY);
            }
        }
    }
}
