package dev.xd1137.playerkernel.viaproxy.command;

import java.util.Collection;
import java.util.Optional;

/**
 * Registry contract. Implementations must make registration and removal atomic.
 * A command is owned by the plugin id supplied at registration time.
 */
public interface CommandRegistry {
    Registration register(String ownerId, CommandSpec command);

    Optional<CommandSpec> find(String rootName);

    Collection<CommandSpec> commands();

    boolean unregister(String ownerId, String rootName);

    int unregisterAll(String ownerId);

    interface Registration extends AutoCloseable {
        String ownerId();
        String rootName();
        @Override
        void close();
    }
}
