package dev.xd1137.playerkernel.viaproxy.command;

/** Resolves command permissions for a session. */
@FunctionalInterface
public interface PermissionProvider {
    boolean hasPermission(CommandSession session, String permission);
}
