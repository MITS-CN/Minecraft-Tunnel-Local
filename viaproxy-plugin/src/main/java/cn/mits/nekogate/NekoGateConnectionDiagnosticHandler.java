package cn.mits.nekogate;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelHandlerContext;
import net.raphimc.netminecraft.packet.Packet;
import net.raphimc.netminecraft.packet.UnknownPacket;
import net.raphimc.viaproxy.proxy.packethandler.PacketHandler;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Records connection-close context without logging chat or authentication payloads.
 * Packet observations are kept in a small in-memory ring buffer and written only
 * when a disconnect happens.
 */
final class NekoGateConnectionDiagnosticHandler extends PacketHandler {
    private static final int RECENT_PACKET_LIMIT = 24;

    private final NekoGateDiagnosticLogger diagnostics;
    private final ArrayDeque<String> recentPackets = new ArrayDeque<>();
    private final AtomicBoolean closeRecorded = new AtomicBoolean();

    NekoGateConnectionDiagnosticHandler(NekoGateDiagnosticLogger diagnostics, ProxyConnection connection) {
        super(connection);
        this.diagnostics = diagnostics;
    }

    void attach() {
        Channel client = this.proxyConnection.getC2P();
        Channel backend = this.proxyConnection.getChannel();

        this.diagnostics.info("connection.opened", context(
                "clientRemote", client.remoteAddress(),
                "backendRemote", backend == null ? null : backend.remoteAddress(),
                "clientProtocol", this.proxyConnection.getClientVersion(),
                "backendProtocol", this.proxyConnection.getServerVersion(),
                "clientState", this.proxyConnection.getC2pConnectionState(),
                "backendState", this.proxyConnection.getP2sConnectionState()));

        client.closeFuture().addListener(ignored -> recordClose("client"));
        if (backend != null) {
            backend.closeFuture().addListener(ignored -> recordClose("backend"));
        }

        installCloseObserver(client, "client");
        installExceptionObserver(client, "client");
        if (backend != null) {
            installCloseObserver(backend, "backend");
            installExceptionObserver(backend, "backend");
        }
    }

    @Override
    public boolean handleC2P(Packet packet, List<io.netty.channel.ChannelFutureListener> listeners) {
        remember("client_to_proxy", packet);
        return true;
    }

    @Override
    public boolean handleP2S(Packet packet, List<io.netty.channel.ChannelFutureListener> listeners) {
        remember("backend_to_client", packet);
        if (packet.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).contains("disconnect")) {
            this.diagnostics.info("connection.disconnect_packet", context(
                    "direction", "backend_to_client",
                    "packetType", packet.getClass().getName(),
                    "packetFields", describeDisconnectPacket(packet),
                    "clientState", this.proxyConnection.getC2pConnectionState(),
                    "backendState", this.proxyConnection.getP2sConnectionState()));
        }
        return true;
    }

    private synchronized void remember(String direction, Packet packet) {
        String description = direction + ":" + packetDescription(packet)
                + " [clientState=" + this.proxyConnection.getC2pConnectionState()
                + ",backendState=" + this.proxyConnection.getP2sConnectionState() + "]";
        if (this.recentPackets.size() == RECENT_PACKET_LIMIT) this.recentPackets.removeFirst();
        this.recentPackets.addLast(description);
    }

    private void recordClose(String side) {
        if (!this.closeRecorded.compareAndSet(false, true)) return;

        Channel client = this.proxyConnection.getC2P();
        Channel backend = this.proxyConnection.getChannel();
        this.diagnostics.info("connection.closed", context(
                "firstClosedSide", side,
                "player", playerName(),
                "clientRemote", client.remoteAddress(),
                "backendRemote", backend == null ? null : backend.remoteAddress(),
                "clientOpen", client.isOpen(),
                "backendOpen", backend != null && backend.isOpen(),
                "clientProtocol", this.proxyConnection.getClientVersion(),
                "backendProtocol", this.proxyConnection.getServerVersion(),
                "clientState", this.proxyConnection.getC2pConnectionState(),
                "backendState", this.proxyConnection.getP2sConnectionState(),
                "recentPackets", recentPacketSnapshot()));
    }

    private void installCloseObserver(Channel channel, String side) {
        String name = "nekogate-close-observer-" + side + "-" + Integer.toHexString(System.identityHashCode(this));
        try {
            // Inbound channelInactive flows from the pipeline head toward the tail.
            // Observe it before ViaProxy's own handler closes the opposite channel.
            channel.pipeline().addFirst(name, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                    recordClose(side);
                    ctx.fireChannelInactive();
                }
            });
        } catch (RuntimeException error) {
            this.diagnostics.error("connection.close_observer_install_failed",
                    context("side", side, "player", playerName()), error);
        }
    }

    private void installExceptionObserver(Channel channel, String side) {
        String name = "nekogate-diagnostics-" + side + "-" + Integer.toHexString(System.identityHashCode(this));
        try {
            channel.pipeline().addLast(name, new ChannelDuplexHandler() {
                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
                    diagnostics.error("connection.pipeline_exception", context(
                            "side", side,
                            "player", playerName(),
                            "clientProtocol", proxyConnection.getClientVersion(),
                            "backendProtocol", proxyConnection.getServerVersion(),
                            "clientState", proxyConnection.getC2pConnectionState(),
                            "backendState", proxyConnection.getP2sConnectionState(),
                            "recentPackets", recentPacketSnapshot()), cause);
                    ctx.fireExceptionCaught(cause);
                }
            });
        } catch (RuntimeException error) {
            this.diagnostics.error("connection.exception_observer_install_failed",
                    context("side", side, "player", playerName()), error);
        }
    }

    private String playerName() {
        var profile = this.proxyConnection.getGameProfile();
        return profile == null ? null : profile.getName();
    }

    private synchronized String recentPacketSnapshot() {
        return String.join(" | ", this.recentPackets);
    }

    private static String packetDescription(Packet packet) {
        if (packet instanceof UnknownPacket unknown) {
            return "UnknownPacket(id=0x" + Integer.toHexString(unknown.packetId)
                    + ",bytes=" + (unknown.data == null ? 0 : unknown.data.length) + ")";
        }
        return packet.getClass().getSimpleName();
    }

    private static String describeDisconnectPacket(Packet packet) {
        StringBuilder result = new StringBuilder();
        for (Class<?> type = packet.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                try {
                    if (!field.trySetAccessible()) continue;
                    Object value = field.get(packet);
                    if (result.length() > 0) result.append(',');
                    result.append(field.getName()).append('=').append(limit(String.valueOf(value), 512));
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // A field that cannot be inspected must not affect packet forwarding.
                }
            }
        }
        return result.toString();
    }

    private static String limit(String value, int maximum) {
        String safe = value == null ? "null" : value.replace('\r', ' ').replace('\n', ' ');
        return safe.length() <= maximum ? safe : safe.substring(0, maximum) + "...";
    }

    private static Map<String, Object> context(Object... values) {
        java.util.LinkedHashMap<String, Object> result = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < values.length; i += 2) {
            result.put(String.valueOf(values[i]), values[i + 1]);
        }
        return result;
    }
}
