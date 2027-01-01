package dev.xd1137.playerkernel.session;

/** Transport/session lifecycle, deliberately separate from the Minecraft protocol phase. */
public enum SessionLifecycleState {
    NEW,
    CONNECTING,
    CONNECTED,
    CLOSING,
    CLOSED,
    FAILED;

    public boolean isTerminal() {
        return this == CLOSED || this == FAILED;
    }
}
