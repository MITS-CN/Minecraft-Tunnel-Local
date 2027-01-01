package dev.xd1137.playerkernel.session;

import java.util.Objects;

/** Transport-neutral backend address. */
public record BackendEndpoint(String host, int port) {
    public BackendEndpoint {
        Objects.requireNonNull(host, "host");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
    }
}
