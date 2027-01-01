package dev.xd1137.playerkernel.packet;

/** Protocol phase associated with a packet at the time it was observed. */
public enum ProtocolState {
    HANDSHAKING,
    STATUS,
    LOGIN,
    CONFIGURATION,
    PLAY
}
