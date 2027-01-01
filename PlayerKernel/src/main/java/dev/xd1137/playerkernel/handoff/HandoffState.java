package dev.xd1137.playerkernel.handoff;

/** Explicit lifecycle of one attempt to move a live client to another backend. */
public enum HandoffState {
    IDLE,
    PREPARING,
    CONNECTING,
    AUTHENTICATING,
    CONFIGURING,
    READY,
    SWITCHING,
    COMPLETED,
    ROLLING_BACK,
    FAILED,
    CLOSED
}
