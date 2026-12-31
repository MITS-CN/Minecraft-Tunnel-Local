package cn.xd1137.viaproxy.commandapi;

import java.net.SocketAddress;

/**
 * Maps ViaProxy's current backend socket address to a stable logical server id.
 * Return null when the backend should be treated as unknown.
 */
@FunctionalInterface
public interface BackendServerResolver {
    String resolve(SocketAddress address);
}
