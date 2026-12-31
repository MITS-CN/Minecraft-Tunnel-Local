package cn.xd1137.viaproxy.commandapi;

/** Resolves command permissions for a session. */
@FunctionalInterface
public interface PermissionProvider {
    boolean hasPermission(CommandSession session, String permission);
}
