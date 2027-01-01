package dev.xd1137.playerkernel.session;

import dev.xd1137.playerkernel.packet.ProtocolState;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Transport-neutral state model for one independently owned backend session.
 *
 * This class does not open sockets or perform protocol I/O. A transport adapter owns
 * those operations and reports their outcomes through the lifecycle methods below.
 */
public final class BackendSession {
    private final UUID id;
    private final BackendEndpoint endpoint;

    private SessionLifecycleState lifecycleState = SessionLifecycleState.NEW;
    private ProtocolState protocolState = ProtocolState.HANDSHAKING;
    private Throwable failure;

    public BackendSession(final BackendEndpoint endpoint) {
        this(UUID.randomUUID(), endpoint);
    }

    public BackendSession(final UUID id, final BackendEndpoint endpoint) {
        this.id = Objects.requireNonNull(id, "id");
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
    }

    public UUID id() {
        return this.id;
    }

    public BackendEndpoint endpoint() {
        return this.endpoint;
    }

    public synchronized SessionLifecycleState lifecycleState() {
        return this.lifecycleState;
    }

    public synchronized ProtocolState protocolState() {
        return this.protocolState;
    }

    public synchronized Optional<Throwable> failure() {
        return Optional.ofNullable(this.failure);
    }

    public synchronized void beginConnect() {
        this.requireLifecycle(SessionLifecycleState.NEW, "begin connection");
        this.lifecycleState = SessionLifecycleState.CONNECTING;
    }

    public synchronized void markConnected() {
        this.requireLifecycle(SessionLifecycleState.CONNECTING, "mark connected");
        this.lifecycleState = SessionLifecycleState.CONNECTED;
    }

    /** Starts orderly shutdown. Returns false if shutdown has already started or finished. */
    public synchronized boolean beginClose() {
        if (this.lifecycleState == SessionLifecycleState.CLOSING
                || this.lifecycleState == SessionLifecycleState.CLOSED
                || this.lifecycleState == SessionLifecycleState.FAILED) {
            return false;
        }
        this.lifecycleState = SessionLifecycleState.CLOSING;
        return true;
    }

    public synchronized void markClosed() {
        this.requireLifecycle(SessionLifecycleState.CLOSING, "mark closed");
        this.lifecycleState = SessionLifecycleState.CLOSED;
    }

    /** Records an unrecoverable transport or protocol failure. */
    public synchronized boolean markFailed(final Throwable cause) {
        Objects.requireNonNull(cause, "cause");
        if (this.lifecycleState == SessionLifecycleState.CLOSED
                || this.lifecycleState == SessionLifecycleState.FAILED) {
            return false;
        }
        this.failure = cause;
        this.lifecycleState = SessionLifecycleState.FAILED;
        return true;
    }

    /**
     * Advances the Minecraft protocol phase independently of transport lifecycle.
     * Legal paths: HANDSHAKING -> STATUS or LOGIN -> PLAY (legacy protocols), or LOGIN -> CONFIGURATION -> PLAY.
     */
    public synchronized void advanceProtocolState(final ProtocolState next) {
        Objects.requireNonNull(next, "next");
        if (this.lifecycleState != SessionLifecycleState.CONNECTED) {
            throw new IllegalStateException("protocol state can only advance while connected");
        }

        final boolean valid = switch (this.protocolState) {
            case HANDSHAKING -> next == ProtocolState.STATUS || next == ProtocolState.LOGIN;
            case LOGIN -> next == ProtocolState.CONFIGURATION || next == ProtocolState.PLAY;
            case CONFIGURATION -> next == ProtocolState.PLAY;
            case STATUS, PLAY -> false;
        };
        if (!valid) {
            throw new IllegalStateException(
                    "invalid protocol transition: " + this.protocolState + " -> " + next
            );
        }
        this.protocolState = next;
    }

    private void requireLifecycle(final SessionLifecycleState expected, final String action) {
        if (this.lifecycleState != expected) {
            throw new IllegalStateException(
                    "cannot " + action + " while lifecycle is " + this.lifecycleState
            );
        }
    }
}
