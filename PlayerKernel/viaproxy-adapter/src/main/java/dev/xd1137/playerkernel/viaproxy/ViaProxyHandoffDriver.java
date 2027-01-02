package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.handoff.HandoffDriver;
import dev.xd1137.playerkernel.handoff.HandoffException;
import dev.xd1137.playerkernel.handoff.HandoffTarget;
import dev.xd1137.playerkernel.packet.PacketEnvelope;
import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendEndpoint;
import dev.xd1137.playerkernel.session.SessionLifecycleState;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.util.ReferenceCountUtil;
import net.raphimc.netminecraft.netty.connection.NetClient;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.netminecraft.packet.impl.play.S2CPlayKeepAlivePacket;
import net.raphimc.viaproxy.proxy.proxy2server.Proxy2ServerHandler;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.lang.reflect.Field;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Experimental ViaProxy handoff adapter.
 *
 * <p>A secondary ProxyConnection reaches PLAY through normal ViaProxy/ViaVersion
 * translation while its translated clientbound PLAY packets are held. The switch
 * then pauses the old backend's inbound handler on its event loop, rebinds only
 * the private primary ProxyConnection channelFuture to the new backend channel,
 * and drains the held packets into the existing client channel. The client channel
 * itself is never replaced or reconnected.</p>
 *
 * <p>Only offline-mode secondary authentication is supported. This class uses
 * ViaProxy internals because the proxy exposes no public backend replacement API.</p>
 */
final class ViaProxyHandoffDriver implements HandoffDriver<Packet>, HandoffTarget<Packet>,
        ViaProxyBackendTransport.InboundObserver {
    private static final int BUFFER_PAUSE_BYTES = 4 * 1024 * 1024;
    private static final int BUFFER_HARD_LIMIT_BYTES = 64 * 1024 * 1024;
    private static final String GATE_NAME = "playerkernel-handoff-gate";
    private static final Field CHANNEL_FUTURE_FIELD = findChannelFutureField();

    private enum Phase {
        IDLE, PREPARING, READY, SWITCHING, SWITCHED, FORWARDING, FAILED, ROLLED_BACK
    }

    private final ViaProxyBackendSessionManager manager;
    private final ProxyConnection primary;
    private final HandoffOptions options;
    private final Channel clientChannel;
    private final Channel oldBackend;
    private final Object lock = new Object();
    private final AtomicBoolean started = new AtomicBoolean();
    private final CompletableFuture<HandoffTarget<Packet>> prepared = new CompletableFuture<>();
    private final CompletableFuture<Void> switched = new CompletableFuture<>();
    private final CompletableFuture<Void> cleanup = new CompletableFuture<>();

    private volatile Phase phase = Phase.IDLE;
    private volatile BackendEndpoint endpoint;
    private volatile ViaProxyBackendSession session;
    private final AtomicReference<HandoffException> primaryLoss = new AtomicReference<>();
    private volatile Consumer<ProtocolState> progress = ignored -> { };
    private volatile ProtocolState lastProtocol = ProtocolState.HANDSHAKING;
    private volatile HandoffGate gate;
    private volatile ChannelFuture oldChannelFuture;
    private volatile CompletableFuture<Void> targetClosed;
    private volatile String playerName;
    private volatile OfflinePlayerDataMigration playerDataMigration;
    private boolean autoReadPaused;
    private final HandoffPlayBuffer heldPlayPackets =
            new HandoffPlayBuffer(BUFFER_PAUSE_BYTES, BUFFER_HARD_LIMIT_BYTES);

    ViaProxyHandoffDriver(final ViaProxyBackendSessionManager manager, final ProxyConnection primary) {
        this(manager, primary, HandoffOptions.safeDefaults());
    }

    ViaProxyHandoffDriver(final ViaProxyBackendSessionManager manager, final ProxyConnection primary,
                          final HandoffOptions options) {
        this.manager = Objects.requireNonNull(manager, "manager");
        this.primary = Objects.requireNonNull(primary, "primary");
        this.options = Objects.requireNonNull(options, "options");
        this.clientChannel = Objects.requireNonNull(primary.getC2P(), "primary client channel");
        this.oldBackend = Objects.requireNonNull(primary.getChannel(), "primary backend channel");
    }

    @Override
    public CompletionStage<HandoffTarget<Packet>> prepare(
            final BackendEndpoint target,
            final Consumer<ProtocolState> progress
    ) {
        this.endpoint = Objects.requireNonNull(target, "target");
        this.progress = Objects.requireNonNull(progress, "progress");
        if (!this.started.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.CONCURRENT_ATTEMPT, "handoff driver is single-use"));
        }
        try {
            validatePrimary();
            requireSupportedPlayerStatePolicy(this.options);
            stagePlayerDataMigration();
            com.viaversion.viaversion.api.protocol.version.ProtocolVersion targetVersion =
                    this.primary.getServerVersion();
            try {
                targetVersion = ViaProxyBackendProtocolProbe.probe(target);
            } catch (final IOException | RuntimeException probeError) {
                // Some deployments disable status replies. Keep the previous
                // fallback for those targets; LOGIN failure still rolls back.
            }
            final ViaProxyBackendSession created =
                    this.manager.createOfflineSession(this.primary, target, this.playerName, targetVersion);
            this.session = created;
            this.phase = Phase.PREPARING;
            created.subscribe(envelope -> { }, error -> { });
            this.manager.observe(created.id(), this::onProtocol, this::onSessionClosed);
            created.transport().setHandoffObserver(this);
            progress.accept(ProtocolState.HANDSHAKING);
            created.connect().whenComplete((ignored, error) -> {
                if (error != null) {
                    this.failPrepare(this.classify(error));
                }
            });
        } catch (final HandoffException error) {
            this.failPrepare(error);
        } catch (final Throwable error) {
            this.failPrepare(new HandoffException(
                    HandoffException.Reason.TARGET_CONNECT_FAILED, "could not create handoff target", error));
        }
        return this.prepared;
    }

    /**
     * Refuse before opening a secondary connection unless the caller explicitly
     * selected either the narrow offline file-snapshot migration or disposable
     * state-loss mode. Online accounts, live save synchronization and general
     * world migration remain unsupported.
     */
    static void requireSupportedPlayerStatePolicy(final HandoffOptions options) {
        if (!options.permitsHandoff()) {
            throw new HandoffException(
                    HandoffException.Reason.UNSUPPORTED_PLAYER_STATE,
                    "authoritative player-state migration is not configured; refusing to replace the live player "
                            + "with destination login defaults (inventory, equipment, experience, game mode, "
                            + "effects and world state would be lost). For a local offline snapshot, set -D"
                            + HandoffOptions.PLAYER_STATE_MODE_PROPERTY + "="
                            + HandoffOptions.OFFLINE_FILE_SNAPSHOT_MODE + " with flushed source and destination "
                            + "playerdata paths; for a disposable test session only, set -D"
                            + HandoffOptions.UNSAFE_PLAYER_STATE_DISCARD_PROPERTY + "=true");
        }
    }

    private void stagePlayerDataMigration() {
        if (!this.options.usesOfflineFileSnapshot()) {
            return;
        }
        final UUID offlineId = UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + this.playerName).getBytes(StandardCharsets.UTF_8));
        try {
            this.playerDataMigration = OfflinePlayerDataMigration.apply(
                    this.options.sourcePlayerData(), this.options.targetPlayerDataDirectory(),
                    offlineId, this.playerName, this.options.includePlayerProgress());
        } catch (final IOException | RuntimeException error) {
            throw new HandoffException(HandoffException.Reason.PLAYER_STATE_MIGRATION_FAILED,
                    "could not stage validated offline playerdata snapshot: " + error.getMessage(), error);
        }
    }

    private void commitPlayerDataMigration(final String reason) {
        final OfflinePlayerDataMigration migration = this.playerDataMigration;
        if (migration != null) {
            migration.commit(reason);
        }
    }

    private void restorePlayerDataMigration(final String reason) {
        final OfflinePlayerDataMigration migration = this.playerDataMigration;
        if (migration != null) {
            migration.restore(reason);
        }
    }

    private void validatePrimary() {
        if (!this.clientChannel.isActive() || !this.oldBackend.isActive() || this.primary.isClosed()) {
            throw new HandoffException(HandoffException.Reason.PRIMARY_INACTIVE, "primary connection is not active");
        }
        if (this.primary.getC2pConnectionState() != net.raphimc.netminecraft.constants.ConnectionState.PLAY
                || this.primary.getP2sConnectionState() != net.raphimc.netminecraft.constants.ConnectionState.PLAY) {
            throw new HandoffException(HandoffException.Reason.PRIMARY_INACTIVE, "primary connection is not in PLAY");
        }
        if (ProxyConnection.fromChannel(this.clientChannel) != this.primary) {
            throw new HandoffException(HandoffException.Reason.PRIMARY_INACTIVE, "primary session association changed");
        }
        if (this.primary.getClass() != ProxyConnection.class) {
            throw new HandoffException(HandoffException.Reason.UNSUPPORTED_PROTOCOL,
                    "only Java ProxyConnection handoff is supported");
        }
        if (this.oldBackend.pipeline().context(Proxy2ServerHandler.class) == null) {
            throw new HandoffException(HandoffException.Reason.UNSUPPORTED_PROTOCOL,
                    "unexpected primary backend pipeline; Proxy2ServerHandler is not installed");
        }
        // The primary backend must use the same protocol version the secondary
        // session factory can translate for. This is validated again before cut.
        if (this.primary.getClientVersion() == null || this.primary.getServerVersion() == null) {
            throw new HandoffException(HandoffException.Reason.UNSUPPORTED_PROTOCOL,
                    "primary protocol versions are unavailable");
        }
        this.playerName = requireSupportedPrimaryIdentity(this.primary.getGameProfile(), this.options);
    }

    /**
     * Validates the identity the offline secondary will present. The default and
     * file-snapshot policies require the primary UUID to equal the offline UUID.
     * Only the explicit disposable-lobby policy permits an authenticated primary
     * profile to continue under the same name's offline UUID.
     */
    static String requireSupportedPrimaryIdentity(
            final com.mojang.authlib.GameProfile profile,
            final HandoffOptions options
    ) {
        Objects.requireNonNull(options, "options");
        if (profile == null || profile.name() == null || profile.id() == null) {
            throw new HandoffException(HandoffException.Reason.UNSUPPORTED_IDENTITY,
                    "primary game profile is unavailable for a same-identity offline handoff");
        }
        final String name = profile.name();
        final UUID offlineUuid = UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        if (!offlineUuid.equals(profile.id()) && !options.allowOfflineIdentityFallback()) {
            // A secondary offline LOGIN cannot preserve an online account's UUID.
            // Refuse rather than silently give the destination a different player.
            throw new HandoffException(HandoffException.Reason.UNSUPPORTED_IDENTITY,
                    "only offline-mode primaries can preserve identity on an offline secondary login");
        }
        return name;
    }

    private void onProtocol(final ProtocolState state) {
        this.lastProtocol = state;
        try {
            this.progress.accept(state);
        } catch (final Throwable error) {
            error.printStackTrace();
        }
        if (state != ProtocolState.PLAY) {
            return;
        }
        final ViaProxyBackendSession target = this.session;
        final Channel targetChannel = this.targetChannel();
        if (target == null || !target.isConnected() || targetChannel == null || !targetChannel.isActive()) {
            return;
        }
        synchronized (this.lock) {
            if (this.phase != Phase.PREPARING || this.prepared.isDone()) {
                return;
            }
            this.phase = Phase.READY;
        }
        this.prepared.complete(this);
    }

    private void onSessionClosed(final Throwable cause) {
        final Throwable effective = unwrap(cause);
        switch (this.phase) {
            case PREPARING, READY -> this.failPrepare(this.classify(effective == null
                    ? new IllegalStateException("secondary backend closed before attachment")
                    : effective));
            case FORWARDING -> {
                // The promoted session is owned by the manager. Once the old
                // backend has been retired there is no safe fallback; closing
                // the client is preferable to leaving a dead proxy session.
                this.clientChannel.close();
            }
            default -> { }
        }
    }

    @Override
    public void onClosed() {
        this.onSessionClosed(new IllegalStateException("secondary backend channel closed"));
    }

    @Override
    public void onFailure(final Throwable cause) {
        if (this.phase == Phase.PREPARING) {
            this.failPrepare(this.classify(cause));
        }
    }

    @Override
    public void onPrimaryClientLost() {
        this.primaryLoss.compareAndSet(null, new HandoffException(
                HandoffException.Reason.CLIENT_CLOSED,
                "primary client disconnected before handoff attachment"));
    }

    @Override
    public void onPrimaryBackendLost() {
        this.primaryLoss.compareAndSet(null, new HandoffException(
                HandoffException.Reason.PRIMARY_INACTIVE,
                "primary backend disconnected before handoff attachment"));
    }

    @Override
    public void onPacket(final PacketEnvelope<Packet> envelope) {
        if (envelope.protocolState() != ProtocolState.PLAY) {
            return;
        }
        final Packet packet = envelope.decodedPacket().orElse(null);
        if (packet == null) {
            this.failPreparationOrSwitch(new HandoffException(
                    HandoffException.Reason.UNSUPPORTED_PROTOCOL, "undecoded PLAY packet cannot be handed off"));
            return;
        }
        // The managed secondary runtime keeps the target alive itself. Forwarding
        // the same keepalive to the client would make the client answer twice.
        if (packet instanceof S2CPlayKeepAlivePacket) {
            return;
        }
        final Phase current = this.phase;
        if (current == Phase.PREPARING || current == Phase.READY || current == Phase.SWITCHING
                || current == Phase.SWITCHED) {
            if (!this.heldPlayPackets.offer(packet, envelope.payload().length)) {
                this.failPreparationOrSwitch(new HandoffException(
                        HandoffException.Reason.SWITCH_FAILED,
                        "target initial world state exceeds the handoff buffer limit"));
                return;
            }
            final Channel targetChannel = this.targetChannel();
            if (this.heldPlayPackets.backpressureRequested() && !this.autoReadPaused && targetChannel != null) {
                this.autoReadPaused = true;
                targetChannel.config().setAutoRead(false);
            }
        } else if (current == Phase.FORWARDING) {
            this.clientChannel.writeAndFlush(packet);
        }
    }

    private void failPreparationOrSwitch(final HandoffException error) {
        final Phase current = this.phase;
        if (current == Phase.PREPARING || current == Phase.READY) {
            this.failPrepare(error);
        } else if (current == Phase.SWITCHING) {
            this.failSwitchBeforeCut(error);
        } else if (current == Phase.SWITCHED) {
            this.undoCut(error);
        }
    }

    private HandoffException classify(final Throwable error) {
        final HandoffException lost = this.primaryLoss.get();
        if (lost != null) {
            return lost;
        }
        return classifyTargetFailure(this.lastProtocol, unwrap(error));
    }

    /**
     * Classifies a failure only after the adapter has established that the primary
     * client and original backend are still responsible for the closure. Otherwise
     * the secondary being torn down by either side would be misreported as a target
     * LOGIN/CONFIGURATION failure.
     */
    static HandoffException classifyTargetFailure(final ProtocolState protocol, final Throwable error) {
        final Throwable cause = unwrap(error);
        final String message = cause == null ? "" : String.valueOf(cause.getMessage());
        if (message.contains("online authentication") || message.contains("encryption")) {
            return new HandoffException(HandoffException.Reason.UNSUPPORTED_IDENTITY,
                    "target requires online authentication; secondary sessions are offline-mode only", cause);
        }
        return switch (protocol) {
            case LOGIN -> new HandoffException(HandoffException.Reason.TARGET_LOGIN_FAILED,
                    "target LOGIN failed", cause);
            case CONFIGURATION -> new HandoffException(HandoffException.Reason.TARGET_CONFIGURATION_FAILED,
                    "target CONFIGURATION failed", cause);
            case PLAY -> new HandoffException(HandoffException.Reason.TARGET_DISCONNECTED,
                    "target disconnected after entering PLAY", cause);
            default -> new HandoffException(HandoffException.Reason.TARGET_CONNECT_FAILED,
                    "target connection failed", cause);
        };
    }

    private void failPrepare(final HandoffException error) {
        synchronized (this.lock) {
            if (this.phase != Phase.PREPARING && this.phase != Phase.READY
                    && this.phase != Phase.IDLE && this.phase != Phase.FAILED) {
                return;
            }
            if (this.phase != Phase.FAILED) {
                this.phase = Phase.FAILED;
            }
        }
        this.prepared.completeExceptionally(error);
        this.finishCleanup(error);
    }

    private void finishCleanup(final Throwable error) {
        final CompletableFuture<Void> closed = this.session == null
                ? CompletableFuture.completedFuture(null) : this.closeTarget();
        closed.whenComplete((ignored, closeError) -> {
            if (closeError != null) {
                PlayerKernelLog.plugin("PLAYER_STATE_ROLLBACK_SKIPPED",
                        "player=" + this.playerName + " reason=target-close-unconfirmed");
                this.cleanup.completeExceptionally(closeError);
                this.switched.completeExceptionally(error);
            } else {
                restorePlayerDataMigration("preparation-failed");
                this.cleanup.complete(null);
                this.switched.completeExceptionally(error);
            }
        });
    }

    @Override
    public CompletionStage<Void> switchPrimary(final HandoffTarget<Packet> target) {
        if (target != this || this.phase != Phase.READY) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.SWITCH_FAILED, "handoff target is not ready"));
        }
        synchronized (this.lock) {
            if (this.phase != Phase.READY) {
                return CompletableFuture.failedFuture(new HandoffException(
                        HandoffException.Reason.SWITCH_FAILED, "handoff attempt is no longer ready"));
            }
            this.phase = Phase.SWITCHING;
        }
        try {
            this.oldBackend.eventLoop().execute(this::pauseOldBackend);
        } catch (final Throwable error) {
            this.failSwitchBeforeCut(error);
        }
        return this.switched;
    }

    /** Runs on the old backend event loop. All previously decoded packets have already been written to c2p. */
    private void pauseOldBackend() {
        try {
            if (!this.oldBackend.isActive() || !this.clientChannel.isActive()) {
                throw new HandoffException(HandoffException.Reason.PRIMARY_INACTIVE,
                        "primary connection closed during handoff");
            }
            if (!(this.oldBackend.pipeline().get("handler") instanceof Proxy2ServerHandler)) {
                throw new HandoffException(HandoffException.Reason.UNSUPPORTED_PROTOCOL,
                        "primary Proxy2ServerHandler changed during handoff");
            }
            final HandoffGate created = new HandoffGate();
            this.oldBackend.pipeline().addBefore("handler", GATE_NAME, created);
            this.gate = created;
            created.open = false;
        } catch (final Throwable error) {
            this.failSwitchBeforeCut(error);
            return;
        }
        try {
            this.oldChannelFuture = (ChannelFuture) CHANNEL_FUTURE_FIELD.get(this.primary);
            this.clientChannel.eventLoop().execute(this::cutOnClientEventLoop);
        } catch (final Throwable error) {
            this.restoreGate();
            this.failSwitchBeforeCut(error);
        }
    }

    /** Runs on the client event loop so client writes observe the rebind atomically. */
    private void cutOnClientEventLoop() {
        final Channel target = this.targetChannel();
        try {
            if (!this.clientChannel.isActive() || !this.clientChannel.isOpen()) {
                throw new HandoffException(HandoffException.Reason.CLIENT_CLOSED, "client closed before attachment");
            }
            if (this.phase != Phase.SWITCHING) {
                throw new HandoffException(HandoffException.Reason.SWITCH_FAILED, "handoff was cancelled before cut");
            }
            if (target == null || !target.isActive() || this.session == null
                    || this.session.lifecycleState() != SessionLifecycleState.CONNECTED
                    || this.session.protocolState() != ProtocolState.PLAY) {
                throw new HandoffException(HandoffException.Reason.TARGET_DISCONNECTED,
                        "target closed before primary cut");
            }
            if (this.primary.getChannel() != this.oldBackend) {
                throw new HandoffException(HandoffException.Reason.SWITCH_FAILED,
                        "primary backend changed concurrently");
            }
            CHANNEL_FUTURE_FIELD.set(this.primary, target.newSucceededFuture());
            this.phase = Phase.SWITCHED;
        } catch (final Throwable error) {
            final HandoffException wrapped = error instanceof HandoffException handoff ? handoff
                    : new HandoffException(HandoffException.Reason.SWITCH_FAILED, "primary cut failed", error);
            this.restoreGate();
            this.failSwitchBeforeCut(wrapped);
            return;
        }
        try {
            target.eventLoop().execute(this::activateOnTargetEventLoop);
        } catch (final Throwable error) {
            this.undoCut(error);
        }
    }

    /** Runs on the target event loop; ordered with every held/delivered backend packet. */
    private void activateOnTargetEventLoop() {
        final Channel target = this.targetChannel();
        if (this.phase != Phase.SWITCHED || target == null || !target.isActive() || this.session == null
                || this.session.lifecycleState() != SessionLifecycleState.CONNECTED) {
            this.undoCut(new HandoffException(HandoffException.Reason.TARGET_DISCONNECTED,
                    "target closed before client traffic was bound"));
            return;
        }
        if (this.autoReadPaused) {
            this.autoReadPaused = false;
            target.config().setAutoRead(true);
        }
        try {
            final java.util.List<Packet> drain = this.heldPlayPackets.drain();
            for (final Packet packet : drain) {
                this.clientChannel.writeAndFlush(packet);
            }
            this.phase = Phase.FORWARDING;
            commitPlayerDataMigration("target-attached");
            this.switched.complete(null);
        } catch (final Throwable error) {
            // Some clientbound packets may already have been scheduled. Restoring
            // A would mix two worlds, so terminate instead of claiming rollback.
            this.phase = Phase.FORWARDING;
            commitPlayerDataMigration("target-attached-during-forward-failure");
            this.switched.completeExceptionally(new HandoffException(
                    HandoffException.Reason.ROLLBACK_FAILED,
                    "target attachment failed after buffered packets were released", error));
            this.clientChannel.close();
            return;
        }
        try {
            this.oldBackend.eventLoop().execute(() -> {
                try {
                    this.oldBackend.pipeline().remove("handler");
                } catch (final RuntimeException ignored) {
                    // The old backend may already have closed after being paused.
                }
                this.oldBackend.close();
            });
        } catch (final RuntimeException ignored) {
            this.oldBackend.close();
        }
    }

    /** Restores routing to A only while B has not yet released any packet to the client. */
    private void undoCut(final Throwable error) {
        try {
            if (this.phase == Phase.SWITCHED || this.phase == Phase.SWITCHING) {
                this.clientChannel.eventLoop().execute(() -> {
                    try {
                        if (this.phase == Phase.SWITCHED && this.oldChannelFuture != null) {
                            CHANNEL_FUTURE_FIELD.set(this.primary, this.oldChannelFuture);
                        }
                    } catch (final Throwable ignored) {
                        // Reported through the failed switch below.
                    }
                    this.restoreGate();
                    this.failSwitchBeforeCut(error);
                });
            }
        } catch (final Throwable schedulingError) {
            this.failSwitchBeforeCut(error);
        }
    }

    private void failSwitchBeforeCut(final Throwable error) {
        final HandoffException wrapped = error instanceof HandoffException handoff ? handoff
                : new HandoffException(HandoffException.Reason.SWITCH_FAILED,
                        "primary switch failed before attachment; original backend restored", error);
        synchronized (this.lock) {
            if (this.phase == Phase.FAILED || this.phase == Phase.ROLLED_BACK || this.phase == Phase.FORWARDING) {
                return;
            }
        }
        this.restoreGate();
        this.phase = Phase.FAILED;
        this.prepared.complete(this);
        this.finishCleanup(wrapped);
    }

    private void restoreGate() {
        final HandoffGate current = this.gate;
        if (current == null) {
            return;
        }
        try {
            if (this.oldBackend.eventLoop().inEventLoop()) {
                current.open = true;
            } else {
                this.oldBackend.eventLoop().execute(() -> current.open = true);
            }
        } catch (final RuntimeException ignored) {
            current.open = true;
        }
    }

    @Override
    public CompletionStage<Void> rollback(final HandoffTarget<Packet> target, final boolean attached) {
        final Phase current = this.phase;
        if (current == Phase.FAILED) {
            return this.cleanup;
        }
        if (current == Phase.ROLLED_BACK) {
            return this.closeTarget();
        }
        if (current == Phase.FORWARDING) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.ROLLBACK_FAILED, "handoff already attached"));
        }
        if (current == Phase.SWITCHING || current == Phase.SWITCHED) {
            return this.cleanup;
        }
        this.phase = Phase.ROLLED_BACK;
        this.restoreGate();
        this.prepared.cancel(false);
        return this.closeTarget();
    }

    @Override
    public void abortPrepare(final BackendEndpoint target) {
        if (this.session == null || !Objects.equals(this.endpoint, target)) {
            return;
        }
        final Phase current = this.phase;
        if (current == Phase.PREPARING || current == Phase.READY) {
            this.phase = Phase.ROLLED_BACK;
            this.restoreGate();
            this.prepared.cancel(false);
            this.closeTarget();
        }
    }

    private CompletableFuture<Void> closeTarget() {
        synchronized (this.lock) {
            if (this.targetClosed != null) {
                return this.targetClosed;
            }
            final CompletableFuture<Void> closing = new CompletableFuture<>();
            this.targetClosed = closing;
            try {
                this.session.closeAsync().whenComplete((ignored, error) -> {
                    if (error != null) {
                        PlayerKernelLog.plugin("PLAYER_STATE_ROLLBACK_SKIPPED",
                                "player=" + this.playerName + " reason=target-close-unconfirmed");
                        closing.completeExceptionally(error);
                    } else {
                        if (this.phase != Phase.FORWARDING) {
                            restorePlayerDataMigration("pre-attachment-rollback");
                            reconcilePlayerDataAfterLateTargetSave(closing);
                        } else {
                            closing.complete(null);
                        }
                    }
                });
            } catch (final Throwable error) {
                closing.completeExceptionally(error);
            }
            return closing;
        }
    }

    /**
     * A rejected destination can save the player it briefly loaded after our
     * first rollback ran. Keep this failed transaction's cleanup open across a
     * short grace period and reconcile only snapshots that actually reappeared
     * or changed. A newer attempt increments the per-path generation, making
     * these passes harmless no-ops for its files.
     */
    private void reconcilePlayerDataAfterLateTargetSave(final CompletableFuture<Void> closing) {
        if (this.playerDataMigration == null) {
            closing.complete(null);
            return;
        }
        final var first = CompletableFuture.runAsync(
                () -> reconcilePlayerDataMigration("late-target-save"),
                CompletableFuture.delayedExecutor(250, TimeUnit.MILLISECONDS));
        first.thenCompose(ignored -> CompletableFuture.runAsync(
                        () -> reconcilePlayerDataMigration("late-target-save-grace"),
                        CompletableFuture.delayedExecutor(1_000, TimeUnit.MILLISECONDS)))
                .whenComplete((ignored, error) -> closing.complete(null));
    }

    private void reconcilePlayerDataMigration(final String reason) {
        final OfflinePlayerDataMigration migration = this.playerDataMigration;
        if (migration != null) {
            migration.reconcileRestored(reason);
        }
    }

    @Override
    public BackendEndpoint endpoint() {
        return this.endpoint;
    }

    @Override
    public CompletionStage<Void> closeAsync() {
        final Phase current = this.phase;
        if (current == Phase.PREPARING || current == Phase.READY) {
            this.phase = Phase.ROLLED_BACK;
            this.prepared.cancel(false);
        }
        return this.session == null ? CompletableFuture.completedFuture(null) : this.closeTarget();
    }

    /**
     * The Netty channel is created asynchronously after the public session. Always
     * resolve it from the transport instead of caching the null seen at creation time.
     */
    private Channel targetChannel() {
        final ViaProxyBackendSession current = this.session;
        return current == null ? null : current.transport().secondaryChannel();
    }

    private static Throwable unwrap(final Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static Field findChannelFutureField() {
        try {
            final Field field = NetClient.class.getDeclaredField("channelFuture");
            field.setAccessible(true);
            return field;
        } catch (final ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static final class HandoffGate extends ChannelInboundHandlerAdapter {
        private volatile boolean open = true;

        @Override
        public void channelRead(final ChannelHandlerContext context, final Object message) {
            if (this.open) {
                context.fireChannelRead(message);
            } else {
                ReferenceCountUtil.release(message);
            }
        }
    }
}
