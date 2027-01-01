package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.handoff.HandoffCoordinator;
import dev.xd1137.playerkernel.handoff.HandoffException;
import dev.xd1137.playerkernel.handoff.HandoffTarget;
import dev.xd1137.playerkernel.session.BackendEndpoint;
import dev.xd1137.playerkernel.session.BackendSessionRegistry;
import dev.xd1137.playerkernel.viaproxy.command.CommandAPI;
import dev.xd1137.playerkernel.viaproxy.command.runtime.CommandRuntime;
import io.netty.channel.Channel;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.plugins.ViaProxyPlugin;
import net.raphimc.viaproxy.plugins.events.ClientLoggedInEvent;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** ViaProxy entry point that exposes the PlayerKernel backend session manager. */
public final class PlayerKernelViaProxyPlugin extends ViaProxyPlugin {
    private static final BackendSessionRegistry<net.raphimc.netminecraft.packet.Packet> SESSION_REGISTRY =
            new BackendSessionRegistry<>();
    private static final ViaProxyBackendSessionManager SESSION_MANAGER =
            new ViaProxyBackendSessionManager(SESSION_REGISTRY);
    private static final ConcurrentHashMap<Channel, HandoffCoordinator<Packet>> HANDOFFS =
            new ConcurrentHashMap<>();
    private static final AtomicLong HANDOFF_IDS = new AtomicLong();
    private final CommandRuntime commandRuntime = new CommandRuntime();
    private Consumer<ClientLoggedInEvent> probeListener;

    /** Registry of independently managed secondary backend sessions. */
    public static BackendSessionRegistry<net.raphimc.netminecraft.packet.Packet> sessions() {
        return SESSION_REGISTRY;
    }

    /** Factory/manager for creating additional independent sessions from a live primary connection. */
    public static ViaProxyBackendSessionManager manager() {
        return SESSION_MANAGER;
    }

    /**
     * Shared command service, available while this ViaProxy plugin is enabled.
     * Dependent plugins declaring PlayerKernel as a ViaProxy dependency see
     * the same instance through their own class loader.
     */
    public static CommandAPI commands() {
        return CommandAPI.get();
    }

    /**
     * Requests one experimental handoff of a live Java primary connection to an
     * offline-mode backend. The same client channel is retained. A successful
     * handoff permanently consumes the primary; failed attempts release their
     * secondary session and may be retried by the caller. A second concurrent
     * request, or any request after success, is rejected.
     */
    public static CompletionStage<Void> requestHandoff(
            final ProxyConnection primary,
            final BackendEndpoint target
    ) {
        final Channel client;
        try {
            client = primary == null ? null : primary.getC2P();
        } catch (final RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
        if (client == null) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.PRIMARY_INACTIVE, "primary client channel is unavailable"));
        }
        final HandoffCoordinator<Packet> coordinator;
        try {
            coordinator = new HandoffCoordinator<>(
                    new ViaProxyHandoffDriver(SESSION_MANAGER, primary), HANDOFF_IDS.incrementAndGet());
        } catch (final RuntimeException error) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.PRIMARY_INACTIVE, "primary is not eligible for handoff", error));
        }
        final HandoffCoordinator<Packet> existing = HANDOFFS.putIfAbsent(client, coordinator);
        if (existing != null) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.CONCURRENT_ATTEMPT,
                    "a handoff has already been attempted for this client channel"));
        }
        final CompletableFuture<Void> result = new CompletableFuture<>();
        coordinator.start(target, HandoffCoordinator.DEFAULT_PREPARE_TIMEOUT)
                .whenComplete((ignored, error) -> {
                    if (error == null) {
                        result.complete(null);
                    } else {
                        HANDOFFS.remove(client, coordinator);
                        result.completeExceptionally(error);
                    }
                });
        return result;
    }

    @Override
    public void onEnable() {
        commandRuntime.start();
        PlayerKernelLog.plugin(
                "ENABLED",
                "backend-session-api=ready commands=ready packet-trace=" + PlayerKernelLog.packetTraceEnabled()
                        + " config=plugins/NekoGate/config.properties"
        );
        probeListener = event -> this.startDefaultProbe(event.getProxyConnection());
        try {
            ViaProxy.EVENT_MANAGER.register(probeListener, ClientLoggedInEvent.class);
        } catch (final RuntimeException | Error failure) {
            probeListener = null;
            commandRuntime.close();
            throw failure;
        }
    }

    @Override
    public void onDisable() {
        if (probeListener != null) {
            ViaProxy.EVENT_MANAGER.unregister(probeListener, ClientLoggedInEvent.class);
            probeListener = null;
        }
        commandRuntime.close();
        SESSION_MANAGER.closeAll().whenComplete((ignored, error) -> {
            if (error != null) {
                PlayerKernelLog.plugin("SHUTDOWN_FAILED", "error=" + error);
            }
        });
    }

    private void startDefaultProbe(final ProxyConnection primary) {
        final String playerName = "PKProbe"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try {
            final ViaProxyBackendSession session = SESSION_MANAGER.createOfflineSession(primary, playerName);
            session.connect().whenComplete((ignored, error) -> {
                if (error != null) {
                    PlayerKernelLog.lifecycle(
                            session.id(), playerName, "CONNECT_FAILED", "error=" + error
                    );
                }
            });
        } catch (final Throwable error) {
            PlayerKernelLog.plugin("PROBE_CREATE_FAILED", "player=" + playerName + " error=" + error);
        }
    }
}
