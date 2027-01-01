package dev.xd1137.playerkernel.session;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe index of application-visible backend sessions.
 *
 * Registration does not transfer transport ownership: each handle's runtime
 * remains responsible for closing its own connection.
 */
public final class BackendSessionRegistry<P> {
    private final ConcurrentMap<UUID, BackendSessionHandle<P>> sessions = new ConcurrentHashMap<>();

    public void register(final BackendSessionHandle<P> handle) {
        Objects.requireNonNull(handle, "handle");
        final BackendSessionHandle<P> previous = this.sessions.putIfAbsent(handle.id(), handle);
        if (previous != null) {
            throw new IllegalStateException("a session with ID " + handle.id() + " is already registered");
        }
    }

    public Optional<BackendSessionHandle<P>> find(final UUID sessionId) {
        return Optional.ofNullable(this.sessions.get(Objects.requireNonNull(sessionId, "sessionId")));
    }

    public List<BackendSessionHandle<P>> sessions() {
        return List.copyOf(this.sessions.values());
    }

    public boolean remove(final UUID sessionId, final BackendSessionHandle<P> expected) {
        return this.sessions.remove(
                Objects.requireNonNull(sessionId, "sessionId"),
                Objects.requireNonNull(expected, "expected")
        );
    }

    public int size() {
        return this.sessions.size();
    }

    /** Closes a snapshot of all registered sessions and removes them from the registry. */
    public CompletionStage<Void> closeAll() {
        final List<BackendSessionHandle<P>> snapshot = this.sessions();
        final CompletableFuture<?>[] closes = snapshot.stream()
                .map(handle -> handle.closeAsync().toCompletableFuture())
                .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(closes).whenComplete((ignored, error) ->
                snapshot.forEach(handle -> this.remove(handle.id(), handle))
        );
    }
}
