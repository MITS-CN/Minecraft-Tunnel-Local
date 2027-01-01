package dev.xd1137.playerkernel.handoff;

import java.util.Objects;

/** A classified handoff failure. Sensitive authentication material must never be attached. */
public final class HandoffException extends RuntimeException {
    public enum Reason {
        PRIMARY_INACTIVE,
        UNSUPPORTED_IDENTITY,
        UNSUPPORTED_PROTOCOL,
        UNSUPPORTED_PLAYER_STATE,
        PLAYER_STATE_MIGRATION_FAILED,
        CONCURRENT_ATTEMPT,
        TARGET_CONNECT_FAILED,
        TARGET_LOGIN_FAILED,
        TARGET_CONFIGURATION_FAILED,
        TARGET_TIMEOUT,
        TARGET_DISCONNECTED,
        SWITCH_FAILED,
        ROLLBACK_FAILED,
        CLIENT_CLOSED,
        NO_ACTIVE_ATTEMPT
    }

    private final Reason reason;

    public HandoffException(final Reason reason, final String message) {
        this(reason, message, null);
    }

    public HandoffException(final Reason reason, final String message, final Throwable cause) {
        super(message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() {
        return this.reason;
    }
}
