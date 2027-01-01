package dev.xd1137.playerkernel.viaproxy.command;

import java.util.Collection;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Thread-safe session store. Re-registering a UUID replaces its previous connection snapshot. */
public final class InMemorySessionManager implements SessionManager {
    private final ConcurrentMap<UUID, CommandSession> sessions = new ConcurrentHashMap<>();

    @Override
    public void register(CommandSession session) {
        if (session == null) throw new NullPointerException("session");
        sessions.put(session.id(), session);
    }

    @Override
    public Optional<CommandSession> find(UUID playerId) {
        return Optional.ofNullable(sessions.get(playerId));
    }

    @Override
    public Optional<CommandSession> findByName(String username) {
        if (username == null) return Optional.empty();
        String expected = username.toLowerCase(Locale.ROOT);
        return sessions.values().stream()
                .filter(session -> session.username().toLowerCase(Locale.ROOT).equals(expected))
                .findFirst();
    }

    @Override
    public boolean updateBackendServer(UUID playerId, String backendServer) {
        return sessions.computeIfPresent(playerId, (id, session) ->
                session.withBackendServer(backendServer)) != null;
    }

    @Override
    public boolean unregister(UUID playerId) {
        return sessions.remove(playerId) != null;
    }

    @Override
    public Collection<CommandSession> sessions() {
        return java.util.List.copyOf(sessions.values());
    }

    @Override
    public void clear() {
        sessions.clear();
    }
}
