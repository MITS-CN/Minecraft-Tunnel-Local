package dev.xd1137.playerkernel.handoff;

import dev.xd1137.playerkernel.session.BackendEndpoint;

import java.util.concurrent.CompletionStage;

/**
 * A backend that an adapter has proved ready for promotion.
 *
 * Closing a target before promotion must never close the primary client channel.
 */
public interface HandoffTarget<P> {
    BackendEndpoint endpoint();

    /** Closes or detaches the staged target. Idempotent. */
    CompletionStage<Void> closeAsync();
}
