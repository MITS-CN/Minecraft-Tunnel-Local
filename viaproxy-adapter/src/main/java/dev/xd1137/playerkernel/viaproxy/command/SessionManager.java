package dev.xd1137.playerkernel.viaproxy.command;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/** Tracks active player sessions independently of ViaProxy connection classes. */
public interface SessionManager {
    void register(CommandSession session);

    Optional<CommandSession> find(UUID playerId);

    Optional<CommandSession> findByName(String username);

    boolean updateBackendServer(UUID playerId, String backendServer);

    boolean unregister(UUID playerId);

    Collection<CommandSession> sessions();

    void clear();
}
