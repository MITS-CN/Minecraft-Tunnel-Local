package cn.mits.nekogate;

import net.lenni0451.lambdaevents.EventHandler;
import net.raphimc.viaproxy.plugins.events.ConnectEvent;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

/** Registers file-only connection diagnostics for each established tunnel. */
final class NekoGateConnectionDiagnosticListener {
    private final NekoGateDiagnosticLogger diagnostics;

    NekoGateConnectionDiagnosticListener(NekoGateDiagnosticLogger diagnostics) {
        this.diagnostics = diagnostics;
    }

    @EventHandler
    public void onConnect(ConnectEvent event) {
        if (this.diagnostics == null || !this.diagnostics.isEnabled()) return;
        ProxyConnection connection = event.getProxyConnection();
        NekoGateConnectionDiagnosticHandler handler =
                new NekoGateConnectionDiagnosticHandler(this.diagnostics, connection);
        connection.getPacketHandlers().add(handler);
        handler.attach();
    }
}
