package dev.xd1137.playerkernel.handoff;

import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendEndpoint;

import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Adapter-specific operations used by {@link HandoffCoordinator}.
 *
 * The driver alone manipulates transport internals. It must stage the target without
 * forwarding its packets to the client, report real protocol observations through
 * {@code progress}, and only attach it in {@link #switchPrimary}.
 */
public interface HandoffDriver<P> {
    CompletionStage<? extends HandoffTarget<P>> prepare(
            BackendEndpoint target,
            Consumer<ProtocolState> progress
    );

    /**
     * Atomically makes the staged target the primary backend. The returned stage must
     * not complete successfully until client traffic is bound to the target.
     */
    CompletionStage<Void> switchPrimary(HandoffTarget<P> target);

    /**
     * Releases an in-progress preparation whose result is no longer wanted, for
     * example because the coordinator deadline expired before a target existed.
     * The default is a no-op for drivers that retain no resources before returning.
     */
    default void abortPrepare(final BackendEndpoint target) {
    }

    /**
     * Reverses a failed switch, or closes an unpromoted target. When {@code attached}
     * is false it must leave the original primary untouched.
     */
    CompletionStage<Void> rollback(HandoffTarget<P> target, boolean attached);
}
