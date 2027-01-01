package dev.xd1137.playerkernel.transport;

import dev.xd1137.playerkernel.packet.PacketEnvelope;

/** Receives packets and terminal transport events from one backend connection. */
@FunctionalInterface
public interface PacketReceiver<P> {
    void receive(PacketEnvelope<P> packet);

    /** Reports an unrecoverable transport or packet-decoding failure. */
    default void onFailure(final Throwable cause) {
    }

    /** Reports that the remote transport channel has become inactive. */
    default void onClosed() {
    }
}
