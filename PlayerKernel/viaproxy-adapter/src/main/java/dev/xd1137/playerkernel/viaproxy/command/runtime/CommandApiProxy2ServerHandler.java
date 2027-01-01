package dev.xd1137.playerkernel.viaproxy.command.runtime;

import io.netty.channel.ChannelHandlerContext;
import net.raphimc.viaproxy.proxy.proxy2server.Proxy2ServerHandler;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

/**
 * Installs the per-connection packet hook before the backend starts sending
 * packets. The normal ViaProxy handler remains responsible for all I/O.
 */
final class CommandApiProxy2ServerHandler extends Proxy2ServerHandler {
    @Override
    public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
        super.channelRegistered(ctx);
        ProxyConnection connection = ProxyConnection.fromChannel(ctx.channel());
        if (connection != null && connection.getPacketHandlers().stream()
                .noneMatch(CommandTreePacketHandler.class::isInstance)) {
            connection.getPacketHandlers().add(new CommandTreePacketHandler(connection));
        }
    }
}
