package dev.xd1137.playerkernel.transport;

import dev.xd1137.playerkernel.session.BackendEndpoint;

import java.util.concurrent.CompletionStage;

/** Creates independent backend connections without exposing transport implementation details. */
@FunctionalInterface
public interface BackendTransport<P> {
    CompletionStage<BackendConnection<P>> connect(
            BackendEndpoint endpoint,
            PacketReceiver<P> inboundPacketReceiver
    );
}
