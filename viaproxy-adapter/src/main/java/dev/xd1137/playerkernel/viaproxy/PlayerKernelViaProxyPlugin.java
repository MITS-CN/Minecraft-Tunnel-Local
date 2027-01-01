package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.handoff.HandoffCoordinator;
import dev.xd1137.playerkernel.handoff.HandoffException;
import dev.xd1137.playerkernel.handoff.HandoffState;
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
import net.raphimc.viaproxy.plugins.events.ConsoleCommandEvent;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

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
    /** Live Java client connections indexed by their client-side channel, for the console control surface. */
    private static final ConcurrentHashMap<Channel, ProxyConnection> PRIMARIES =
            new ConcurrentHashMap<>();
    private static final AtomicLong HANDOFF_IDS = new AtomicLong();
    private final CommandRuntime commandRuntime = new CommandRuntime();
    private Consumer<ClientLoggedInEvent> loginListener;
    private Consumer<ConsoleCommandEvent> consoleListener;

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
        return requestHandoff(primary, target, HandoffOptions.fromSystemProperties());
    }

    /**
     * Options-aware overload for callers that want explicit control over the
     * disposable-session state-loss opt-in. The two-argument overload is safe
     * by default and refuses state-destructive handoff.
     */
    public static CompletionStage<Void> requestHandoff(
            final ProxyConnection primary,
            final BackendEndpoint target,
            final HandoffOptions options
    ) {
        final Channel client;
        try {
            java.util.Objects.requireNonNull(options, "options");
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
                    new ViaProxyHandoffDriver(SESSION_MANAGER, primary, options), HANDOFF_IDS.incrementAndGet());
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

    /**
     * Cancels the in-flight preparation for this client before attachment. This is a
     * no-op after a successful handoff; it never tears down a promoted target. If no
     * attempt exists for the client the returned stage fails with NO_ACTIVE_ATTEMPT.
     */
    public static CompletionStage<Void> cancelHandoff(final ProxyConnection primary) {
        final Channel client;
        try {
            client = primary == null ? null : primary.getC2P();
        } catch (final RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
        final HandoffCoordinator<Packet> coordinator = client == null ? null : HANDOFFS.get(client);
        if (coordinator == null) {
            return CompletableFuture.failedFuture(new HandoffException(
                    HandoffException.Reason.NO_ACTIVE_ATTEMPT,
                    "no handoff attempt is active for this client"));
        }
        return coordinator.cancel();
    }

    @Override
    public void onEnable() {
        commandRuntime.start();
        PlayerKernelLog.plugin(
                "ENABLED",
                "backend-session-api=ready commands=ready packet-trace=" + PlayerKernelLog.packetTraceEnabled()
                        + " config=plugins/NekoGate/config.properties state-policy="
                        + (HandoffOptions.fromSystemProperties().allowUnsafePlayerStateDiscard()
                                ? "UNSAFE_DISCARD_OPT_IN" : "REFUSE_UNVERIFIED_MIGRATION")
        );
        loginListener = event -> this.registerPrimary(event.getProxyConnection());
        consoleListener = this::onConsoleCommand;
        try {
            ViaProxy.EVENT_MANAGER.register(loginListener, ClientLoggedInEvent.class);
            ViaProxy.EVENT_MANAGER.register(consoleListener, ConsoleCommandEvent.class);
        } catch (final RuntimeException | Error failure) {
            if (loginListener != null) {
                ViaProxy.EVENT_MANAGER.unregister(loginListener, ClientLoggedInEvent.class);
            }
            loginListener = null;
            consoleListener = null;
            commandRuntime.close();
            throw failure;
        }
    }

    @Override
    public void onDisable() {
        if (loginListener != null) {
            ViaProxy.EVENT_MANAGER.unregister(loginListener, ClientLoggedInEvent.class);
            loginListener = null;
        }
        if (consoleListener != null) {
            ViaProxy.EVENT_MANAGER.unregister(consoleListener, ConsoleCommandEvent.class);
            consoleListener = null;
        }
        PRIMARIES.clear();
        commandRuntime.close();
        SESSION_MANAGER.closeAll().whenComplete((ignored, error) -> {
            if (error != null) {
                PlayerKernelLog.plugin("SHUTDOWN_FAILED", "error=" + error);
            }
        });
    }

    private void registerPrimary(final ProxyConnection primary) {
        if (primary == null) {
            return;
        }
        final Channel client = primary.getC2P();
        if (client == null) {
            return;
        }
        PRIMARIES.put(client, primary);
        client.closeFuture().addListener(ignored -> PRIMARIES.remove(client, primary));
    }

    /**
     * Operator console surface. These commands are handled before ViaProxy's
     * Brigadier dispatcher, so no server-side command tree is required.
     *
     * <pre>
     *   pk status
     *   pk handoff &lt;player&gt; &lt;target-host&gt;:&lt;target-port&gt;
     *   pk cancel &lt;player&gt;
     * </pre>
     */
    private void onConsoleCommand(final ConsoleCommandEvent event) {
        if (!"pk".equalsIgnoreCase(event.getCommand())) {
            return;
        }
        event.setCancelled(true);
        final String[] args = event.getArgs();
        try {
            if (args.length == 1 && "status".equalsIgnoreCase(args[0])) {
                final StringBuilder status = new StringBuilder("players=");
                status.append(PRIMARIES.size());
                PRIMARIES.forEach((channel, connection) -> status.append(" ")
                        .append(displayName(connection))
                        .append(channel.isActive() ? "(active)" : "(closed)"));
                PlayerKernelLog.plugin("STATUS", status.toString());
                return;
            }
            if (args.length == 3 && "handoff".equalsIgnoreCase(args[0])) {
                final ProxyConnection primary = findPrimary(args[1]);
                if (primary == null) {
                    PlayerKernelLog.plugin("COMMAND_ERROR", "player-not-found=" + args[1]);
                    return;
                }
                final BackendEndpoint target = parseTarget(args[2]);
                final String playerName = displayName(primary);
                PlayerKernelLog.plugin("HANDOFF_REQUEST", "player=" + playerName + " target=" + args[2]);
                requestHandoff(primary, target).whenComplete((ignored, error) ->
                        PlayerKernelLog.plugin(error == null ? "HANDOFF_SUCCEEDED" : "HANDOFF_FAILED",
                                "player=" + playerName + " target=" + args[2]
                                        + (error == null ? "" : " error=" + error)));
                return;
            }
            if (args.length == 2 && "cancel".equalsIgnoreCase(args[0])) {
                final ProxyConnection primary = findPrimary(args[1]);
                if (primary == null) {
                    PlayerKernelLog.plugin("COMMAND_ERROR", "player-not-found=" + args[1]);
                    return;
                }
                final HandoffCoordinator<Packet> coordinator = HANDOFFS.get(primary.getC2P());
                if (coordinator == null) {
                    PlayerKernelLog.plugin("COMMAND_ERROR", "no-active-handoff=" + args[1]);
                    return;
                }
                final HandoffState state = coordinator.state();
                if (state != HandoffState.IDLE && state != HandoffState.PREPARING
                        && state != HandoffState.CONNECTING && state != HandoffState.AUTHENTICATING
                        && state != HandoffState.CONFIGURING && state != HandoffState.READY) {
                    // Cancellation never interrupts an in-flight cut or tears down a promoted target.
                    PlayerKernelLog.plugin("HANDOFF_CANCEL_IGNORED",
                            "player=" + args[1] + " state=" + state);
                    return;
                }
                coordinator.cancel().whenComplete((ignored, error) -> {
                    if (error != null) {
                        PlayerKernelLog.plugin("HANDOFF_CANCEL_FAILED",
                                "player=" + args[1] + " state=" + state + " error=" + error);
                    } else {
                        PlayerKernelLog.plugin("HANDOFF_CANCELLED",
                                "player=" + args[1] + " previousState=" + state);
                    }
                    HANDOFFS.remove(primary.getC2P(), coordinator);
                });
                return;
            }
            PlayerKernelLog.plugin("COMMAND_ERROR", "usage=\"pk status | pk handoff <player> <host:port> | pk cancel <player>\"");
        } catch (final RuntimeException error) {
            PlayerKernelLog.plugin("COMMAND_ERROR", "error=" + error);
        }
    }

    private static ProxyConnection findPrimary(final String playerName) {
        for (final ProxyConnection connection : PRIMARIES.values()) {
            final Channel channel = connection.getC2P();
            if (channel != null && channel.isActive() && displayName(connection).equalsIgnoreCase(playerName)) {
                return connection;
            }
        }
        return null;
    }

    private static String displayName(final ProxyConnection connection) {
        return connection.getGameProfile() == null ? "-" : connection.getGameProfile().name();
    }

    static BackendEndpoint parseTarget(final String value) {
        final int separator = value == null ? -1 : value.lastIndexOf(':');
        if (separator <= 0 || separator == value.length() - 1) {
            throw new IllegalArgumentException("target must be host:port");
        }
        final String host = value.substring(0, separator);
        final int port;
        try {
            port = Integer.parseInt(value.substring(separator + 1));
        } catch (final NumberFormatException error) {
            throw new IllegalArgumentException("target port must be an integer", error);
        }
        return new BackendEndpoint(host, port);
    }
}
