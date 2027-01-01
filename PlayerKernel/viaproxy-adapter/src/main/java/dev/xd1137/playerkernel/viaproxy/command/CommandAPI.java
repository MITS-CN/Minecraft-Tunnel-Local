package dev.xd1137.playerkernel.viaproxy.command;

import java.net.SocketAddress;
import java.util.Objects;

/**
 * Public entry point for commands hosted by the PlayerKernel ViaProxy plugin.
 *
 * Dependent plugins declare {@code PlayerKernel} in viaproxy.yml. ViaProxy
 * wires the dependent plugin class loader to PlayerKernel's class loader
 * before enabling it, so this class and its singleton are shared.
 */
public final class CommandAPI {
    private static volatile CommandAPI instance;

    private final CommandRegistry commands;
    private final SessionManager sessions;
    private volatile PermissionProvider permissionProvider = (session, permission) -> false;
    private volatile BackendServerResolver backendServerResolver =
            address -> address == null ? null : address.toString();

    private CommandAPI(CommandRegistry commands, SessionManager sessions) {
        this.commands = Objects.requireNonNull(commands, "commands");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    /** Called by PlayerKernelViaProxyPlugin while the ViaProxy plugin is enabled. */
    public static synchronized CommandAPI initialize() {
        if (instance != null) {
            throw new IllegalStateException("PlayerKernel commands are already initialized");
        }
        instance = new CommandAPI(new SimpleCommandRegistry(), new InMemorySessionManager());
        return instance;
    }

    /** Returns the shared API instance. Requires the PlayerKernel plugin to be enabled first. */
    public static CommandAPI get() {
        CommandAPI current = instance;
        if (current == null) {
            throw new IllegalStateException("PlayerKernel commands are not initialized; "
                    + "declare 'PlayerKernel' in viaproxy.yml depends");
        }
        return current;
    }

    /** Shuts down the runtime service and clears transient player sessions. */
    public static synchronized void shutdown() {
        if (instance != null) {
            instance.sessions.clear();
            instance = null;
        }
    }

    public CommandRegistry commands() {
        return commands;
    }

    /** Shared player-session store for dependent plugins. */
    public SessionManager sessions() {
        return sessions;
    }

    /**
     * Installs the permission resolver used by runtime command dispatch and
     * completion. Permissions are denied by default when no resolver is set.
     */
    public void setPermissionProvider(PermissionProvider permissionProvider) {
        this.permissionProvider = Objects.requireNonNull(permissionProvider, "permissionProvider");
    }

    /**
     * Installs a resolver that maps ViaProxy backend socket addresses to
     * logical names such as "lobby" or "survival". By default the socket
     * address string is stored.
     */
    public void setBackendServerResolver(BackendServerResolver resolver) {
        this.backendServerResolver = Objects.requireNonNull(resolver, "resolver");
    }

    /** Resolves the current backend address to the identifier stored in player sessions. */
    public String resolveBackendServer(SocketAddress address) {
        return backendServerResolver.resolve(address);
    }

    /** Checks a command's permission for runtime visibility and execution. */
    public boolean hasPermission(CommandSession session, String permission) {
        return permission == null || permission.isBlank()
                || (session != null && permissionProvider.hasPermission(session, permission));
    }

    /** Creates a dispatcher backed by this API's registry and permission resolver. */
    public CommandDispatcher dispatcher() {
        return new CommandDispatcher(commands, (session, permission) ->
                permissionProvider.hasPermission(session, permission));
    }
}
