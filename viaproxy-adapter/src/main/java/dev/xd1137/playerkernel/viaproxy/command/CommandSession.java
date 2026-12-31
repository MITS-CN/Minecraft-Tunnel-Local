package dev.xd1137.playerkernel.viaproxy.command;

import java.util.Objects;
import java.util.UUID;

/**
 * Transport-neutral snapshot of a player connection.
 * The sender remains opaque so consumers do not need ViaProxy internals.
 */
public record CommandSession(
        UUID id,
        String username,
        Object sender,
        String backendServer,
        int protocolVersion,
        long joinedAtMillis
) {
    public CommandSession {
        Objects.requireNonNull(id, "id");
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username must not be blank");
        }
        if (protocolVersion < 0) {
            throw new IllegalArgumentException("protocolVersion must not be negative");
        }
        if (joinedAtMillis < 0) {
            throw new IllegalArgumentException("joinedAtMillis must not be negative");
        }
    }

    public CommandSession withBackendServer(String server) {
        return new CommandSession(id, username, sender, server, protocolVersion, joinedAtMillis);
    }
}
