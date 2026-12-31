package cn.xd1137.viaproxy.commandapi.runtime;

import cn.xd1137.viaproxy.commandapi.CommandAPI;
import cn.xd1137.viaproxy.commandapi.CommandSession;
import io.netty.channel.ChannelFutureListener;
import net.raphimc.viaproxy.ViaProxy;
import net.raphimc.viaproxy.plugins.events.ClientLoggedInEvent;
import net.raphimc.viaproxy.plugins.events.Proxy2ServerHandlerCreationEvent;
import net.raphimc.viaproxy.proxy.proxy2server.Proxy2ServerHandler;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Bridges ViaProxy's authenticated-client lifecycle into the public session store
 * and installs the command-tree packet hook on standard Java backend connections.
 *
 * Backend names are intentionally left unset here: ClientLoggedInEvent does not
 * identify a backend server, and a server-id hash is not a reversible name.
 */
final class ViaProxySessionListener implements AutoCloseable {
    private final Consumer<ClientLoggedInEvent> loginHandler = this::onClientLoggedIn;
    private final Consumer<Proxy2ServerHandlerCreationEvent> handlerCreation =
            this::onProxy2ServerHandlerCreation;
    private boolean registered;

    void register() {
        if (registered) return;
        ViaProxy.EVENT_MANAGER.register(loginHandler, 0, ClientLoggedInEvent.class);
        ViaProxy.EVENT_MANAGER.register(handlerCreation, 0, Proxy2ServerHandlerCreationEvent.class);
        registered = true;
    }

    private void onProxy2ServerHandlerCreation(Proxy2ServerHandlerCreationEvent event) {
        if (event.isLegacyPassthrough()) return;

        // Do not replace a handler installed by another plugin. The standard
        // handler is the supported extension point for this packet hook.
        if (event.getHandler() != null
                && event.getHandler().getClass() == Proxy2ServerHandler.class) {
            event.setHandler(new CommandApiProxy2ServerHandler());
        }
    }

    private void onClientLoggedIn(ClientLoggedInEvent event) {
        ProxyConnection connection = event.getProxyConnection();
        if (connection == null || connection.getGameProfile() == null
                || connection.getGameProfile().id() == null
                || connection.getClientVersion() == null) {
            return;
        }

        UUID playerId = connection.getGameProfile().id();
        String username = connection.getGameProfile().name();
        if (username == null || username.isBlank()) return;

        CommandSession session = new CommandSession(
                playerId,
                username,
                connection,
                null,
                connection.getClientVersion().getVersion(),
                System.currentTimeMillis()
        );
        // Capture the store so delayed channel-close callbacks remain safe
        // after NekoGate begins shutting down its embedded command runtime.
        var sessions = CommandAPI.get().sessions();
        sessions.register(session);

        // Do not let an old connection's delayed close remove a newer reconnect.
        connection.getC2P().closeFuture().addListener((ChannelFutureListener) future ->
                sessions.find(playerId)
                        .filter(current -> current.sender() == connection)
                        .ifPresent(current -> sessions.unregister(playerId)));
    }

    @Override
    public void close() {
        if (!registered) return;
        ViaProxy.EVENT_MANAGER.unregister(loginHandler, ClientLoggedInEvent.class);
        ViaProxy.EVENT_MANAGER.unregister(handlerCreation, Proxy2ServerHandlerCreationEvent.class);
        registered = false;
    }
}
