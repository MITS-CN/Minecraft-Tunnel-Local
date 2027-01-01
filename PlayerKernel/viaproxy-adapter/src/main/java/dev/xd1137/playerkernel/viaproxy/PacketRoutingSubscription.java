package dev.xd1137.playerkernel.viaproxy;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Idempotent handle for a primary-client-to-secondary-session packet route. */
public final class PacketRoutingSubscription implements AutoCloseable {
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Runnable closeAction;

    PacketRoutingSubscription(final Runnable closeAction) {
        this.closeAction = Objects.requireNonNull(closeAction, "closeAction");
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            this.closeAction.run();
        }
    }

    public boolean isClosed() {
        return this.closed.get();
    }
}
