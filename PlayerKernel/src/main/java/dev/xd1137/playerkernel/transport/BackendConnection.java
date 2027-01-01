package dev.xd1137.playerkernel.transport;

import dev.xd1137.playerkernel.packet.PacketEnvelope;

import java.util.concurrent.CompletionStage;

/** One independently owned connection to a backend server. */
public interface BackendConnection<P> {
    /** Sends one serverbound packet through this connection. */
    CompletionStage<Void> send(PacketEnvelope<P> packet);

    /** Closes this connection and completes when the transport is closed. */
    CompletionStage<Void> close();

    /** Whether the underlying transport is currently open. */
    boolean isOpen();
}
