package dev.xd1137.playerkernel.packet;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Synchronous, thread-safe listener registry for packets belonging to one session.
 *
 * Dispatch runs on the calling thread. A transport adapter should call publish from
 * the owning channel's event loop when listener ordering must follow packet I/O.
 */
public final class PacketEventDispatcher<P> {
    private final CopyOnWriteArrayList<Registration<P>> listeners = new CopyOnWriteArrayList<>();

    public Subscription subscribe(final Consumer<PacketEnvelope<P>> listener) {
        return this.subscribe(listener, Throwable::printStackTrace);
    }

    /**
     * Subscribe with an explicit callback-failure handler. A failing listener does not
     * prevent other listeners from receiving the packet or escape into the transport event loop.
     */
    public Subscription subscribe(
            final Consumer<PacketEnvelope<P>> listener,
            final Consumer<Throwable> errorHandler
    ) {
        final Registration<P> registration = new Registration<>(
                Objects.requireNonNull(listener, "listener"),
                Objects.requireNonNull(errorHandler, "errorHandler")
        );
        this.listeners.add(registration);
        return new Subscription(() -> this.listeners.remove(registration));
    }

    public void publish(final PacketEnvelope<P> packet) {
        Objects.requireNonNull(packet, "packet");
        for (Registration<P> registration : this.listeners) {
            try {
                registration.listener().accept(packet);
            } catch (final Throwable listenerError) {
                try {
                    registration.errorHandler().accept(listenerError);
                } catch (final Throwable reportingError) {
                    reportingError.printStackTrace();
                }
            }
        }
    }

    public int listenerCount() {
        return this.listeners.size();
    }

    private record Registration<P>(
            Consumer<PacketEnvelope<P>> listener,
            Consumer<Throwable> errorHandler
    ) {
    }

    public static final class Subscription implements AutoCloseable {
        private final Runnable unsubscribe;
        private boolean closed;

        private Subscription(final Runnable unsubscribe) {
            this.unsubscribe = unsubscribe;
        }

        @Override
        public synchronized void close() {
            if (!this.closed) {
                this.closed = true;
                this.unsubscribe.run();
            }
        }

        public synchronized boolean isClosed() {
            return this.closed;
        }
    }
}
