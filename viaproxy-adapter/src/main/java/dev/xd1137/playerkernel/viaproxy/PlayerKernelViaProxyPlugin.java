package dev.xd1137.playerkernel.viaproxy;

import dev.xd1137.playerkernel.session.BackendSessionRegistry;
import dev.xd1137.playerkernel.viaproxy.command.CommandAPI;
import dev.xd1137.playerkernel.viaproxy.command.runtime.CommandRuntime;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.plugins.ViaProxyPlugin;
import net.raphimc.viaproxy.plugins.events.ClientLoggedInEvent;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.util.UUID;
import java.util.function.Consumer;

/** ViaProxy entry point that exposes the PlayerKernel backend session manager. */
public final class PlayerKernelViaProxyPlugin extends ViaProxyPlugin {
    private static final BackendSessionRegistry<net.raphimc.netminecraft.packet.Packet> SESSION_REGISTRY =
            new BackendSessionRegistry<>();
    private static final ViaProxyBackendSessionManager SESSION_MANAGER =
            new ViaProxyBackendSessionManager(SESSION_REGISTRY);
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
