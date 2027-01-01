package dev.xd1137.playerkernel.handoff;

import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendEndpoint;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs one handoff attempt at a time and owns its state transitions.
 *
 * It is deliberately independent of Netty and ViaProxy. A failed preparation rolls
 * back before any primary mutation; a failure after attachment is reported as a
 * failed switch, never as success. The coordinator is single-use after a successful
 * or failed attempt so a stale completion cannot mutate a later client session.
 */
public final class HandoffCoordinator<P> {
    public static final Duration DEFAULT_PREPARE_TIMEOUT = Duration.ofSeconds(30);

    private static final ScheduledExecutorService DEADLINES =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                final Thread thread = new Thread(runnable, "playerkernel-handoff-deadline");
                thread.setDaemon(true);
                return thread;
            });

    private final HandoffDriver<P> driver;
    private final long attemptId;
    private final Object lock = new Object();

    private HandoffState state = HandoffState.IDLE;
    private HandoffTarget<P> target;
    private CompletableFuture<HandoffTarget<P>> result;
    private ScheduledFuture<?> deadline;
    private HandoffException failure;
    private BackendEndpoint attemptEndpoint;
    private boolean rollbackStarted;
    private boolean closeRequested;

    public HandoffCoordinator(final HandoffDriver<P> driver, final long attemptId) {
        this.driver = Objects.requireNonNull(driver, "driver");
        if (attemptId <= 0) {
            throw new IllegalArgumentException("attemptId must be positive");
        }
        this.attemptId = attemptId;
    }

    /** Starts this single attempt. Completion means the client is already attached to the target. */
    public CompletionStage<HandoffTarget<P>> start(
            final BackendEndpoint endpoint,
            final Duration prepareTimeout
    ) {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(prepareTimeout, "prepareTimeout");
        if (prepareTimeout.isZero() || prepareTimeout.isNegative()) {
            throw new IllegalArgumentException("prepareTimeout must be positive");
        }
        final CompletableFuture<HandoffTarget<P>> attempt;
        synchronized (this.lock) {
            if (this.state != HandoffState.IDLE) {
                final HandoffException busy = new HandoffException(
                        HandoffException.Reason.CONCURRENT_ATTEMPT,
                        "handoff attempt already started in state " + this.state
                );
                return CompletableFuture.failedFuture(busy);
            }
            this.state = HandoffState.PREPARING;
            this.attemptEndpoint = endpoint;
            this.result = new CompletableFuture<>();
            attempt = this.result;
            this.deadline = DEADLINES.schedule(
                    () -> this.onDeadline(endpoint, prepareTimeout), prepareTimeout.toMillis(), TimeUnit.MILLISECONDS
            );
        }

        final CompletionStage<? extends HandoffTarget<P>> prepared;
        try {
            prepared = Objects.requireNonNull(
                    this.driver.prepare(endpoint, protocol -> this.onProgress(protocol)),
                    "handoff driver returned a null prepare stage"
            );
        } catch (final Throwable error) {
            this.onPrepared(null, error);
            return attempt;
        }
        prepared.whenComplete(this::onPrepared);
        return attempt;
    }

    public HandoffState state() {
        synchronized (this.lock) {
            return this.state;
        }
    }

    public long attemptId() {
        return this.attemptId;
    }

    public Optional<HandoffTarget<P>> target() {
        synchronized (this.lock) {
            return Optional.ofNullable(this.target);
        }
    }

    public Optional<HandoffException> failure() {
        synchronized (this.lock) {
            return Optional.ofNullable(this.failure);
        }
    }

    /**
     * Cancels an attempt that has not been attached. A successful or already attached
     * session is left alone: closing an application must not tear down a live client.
     */
    public CompletionStage<Void> cancel() {
        final ScheduledFuture<?> pendingDeadline;
        synchronized (this.lock) {
            if (this.state == HandoffState.IDLE) {
                this.state = HandoffState.CLOSED;
                return CompletableFuture.completedFuture(null);
            }
            if (this.state == HandoffState.COMPLETED || this.state == HandoffState.CLOSED) {
                return CompletableFuture.completedFuture(null);
            }
            if (this.state == HandoffState.SWITCHING || this.state == HandoffState.ROLLING_BACK
                    || this.state == HandoffState.FAILED) {
                return this.result == null ? CompletableFuture.completedFuture(null)
                        : this.result.handle((ignored, error) -> null);
            }
            this.closeRequested = true;
            pendingDeadline = this.deadline;
        }
        if (pendingDeadline != null) {
            pendingDeadline.cancel(false);
        }
        this.failBeforeCommit(
                new HandoffException(HandoffException.Reason.CLIENT_CLOSED, "handoff cancelled before attachment")
        );
        return CompletableFuture.completedFuture(null);
    }

    private void onProgress(final ProtocolState protocol) {
        if (protocol == null) {
            return;
        }
        synchronized (this.lock) {
            if (this.closeRequested || this.isTerminal()) {
                return;
            }
            final HandoffState observed = switch (protocol) {
                case HANDSHAKING -> HandoffState.CONNECTING;
                case LOGIN -> HandoffState.AUTHENTICATING;
                case CONFIGURATION -> HandoffState.CONFIGURING;
                case PLAY -> HandoffState.READY;
                case STATUS -> null;
            };
            if (observed == null) {
                return;
            }
            final boolean preparationPhase = this.state == HandoffState.PREPARING
                    || this.state == HandoffState.CONNECTING
                    || this.state == HandoffState.AUTHENTICATING
                    || this.state == HandoffState.CONFIGURING
                    || this.state == HandoffState.READY;
            if (preparationPhase && observed.ordinal() > this.state.ordinal()) {
                this.state = observed;
            }
        }
    }

    private void onDeadline(final BackendEndpoint endpoint, final Duration timeout) {
        final boolean expired;
        synchronized (this.lock) {
            final boolean preparing = this.state == HandoffState.PREPARING
                    || this.state == HandoffState.CONNECTING
                    || this.state == HandoffState.AUTHENTICATING
                    || this.state == HandoffState.CONFIGURING
                    || this.state == HandoffState.READY;
            expired = preparing && !this.closeRequested;
        }
        if (expired) {
            this.failBeforeCommit(new HandoffException(
                    HandoffException.Reason.TARGET_TIMEOUT,
                    "target " + endpoint + " did not become ready within " + timeout.toMillis() + " ms"
            ));
        }
    }

    private void onPrepared(final HandoffTarget<P> prepared, final Throwable error) {
        final Throwable unwrapped = unwrap(error);
        final boolean late;
        final boolean alreadyFailed;
        synchronized (this.lock) {
            late = this.state == HandoffState.ROLLING_BACK || this.state == HandoffState.CLOSED
                    || this.state == HandoffState.FAILED;
            alreadyFailed = this.result != null && this.result.isDone();
            if (!late && !alreadyFailed && unwrapped == null && prepared != null) {
                // Publish the staged target and READY transition atomically. A timeout
                // between separate synchronized blocks could otherwise start rollback
                // and then have this callback overwrite ROLLING_BACK with READY.
                this.target = prepared;
                if (!this.closeRequested) {
                    this.state = HandoffState.READY;
                }
            }
        }
        if (late || alreadyFailed) {
            if (prepared != null) {
                this.driver.rollback(prepared, false).whenComplete((ignored, ignoredError) -> { });
            }
            return;
        }
        if (unwrapped != null || prepared == null) {
            final HandoffException classified = unwrapped instanceof HandoffException handoff
                    ? handoff
                    : new HandoffException(
                            HandoffException.Reason.TARGET_CONNECT_FAILED,
                            "could not prepare handoff target",
                            unwrapped == null ? new NullPointerException("driver returned a null target") : unwrapped
                    );
            this.failBeforeCommit(classified);
            return;
        }

        if (this.closeRequested) {
            this.failBeforeCommit(new HandoffException(
                    HandoffException.Reason.CLIENT_CLOSED, "handoff cancelled while preparing"
            ));
            return;
        }
        this.beginCommit(prepared);
    }

    private void beginCommit(final HandoffTarget<P> prepared) {
        final ScheduledFuture<?> pendingDeadline;
        final boolean ready;
        synchronized (this.lock) {
            // A deadline, cancellation or driver callback may have moved the attempt
            // out of READY after onPrepared released the lock. Only READY may switch.
            ready = !this.closeRequested && this.state == HandoffState.READY
                    && this.result != null && !this.result.isDone();
            if (ready) {
                this.state = HandoffState.SWITCHING;
                pendingDeadline = this.deadline;
                pendingDeadline.cancel(false);
            } else {
                pendingDeadline = null;
            }
        }
        if (!ready) {
            if (this.closeRequested) {
                this.failBeforeCommit(new HandoffException(
                        HandoffException.Reason.CLIENT_CLOSED, "handoff cancelled before attachment"
                ));
            }
            return;
        }
        final CompletionStage<Void> switching;
        try {
            switching = Objects.requireNonNull(
                    this.driver.switchPrimary(prepared), "handoff driver returned a null switch stage"
            );
        } catch (final Throwable error) {
            this.onSwitched(prepared, error);
            return;
        }
        switching.whenComplete((ignored, error) -> this.onSwitched(prepared, error));
    }

    private void onSwitched(final HandoffTarget<P> prepared, final Throwable error) {
        final Throwable unwrapped = unwrap(error);
        if (unwrapped == null) {
            synchronized (this.lock) {
                this.state = HandoffState.COMPLETED;
            }
            this.result.complete(prepared);
            return;
        }

        synchronized (this.lock) {
            this.state = HandoffState.ROLLING_BACK;
            this.rollbackStarted = true;
        }
        final CompletionStage<Void> rollingBack;
        try {
            rollingBack = Objects.requireNonNull(
                    this.driver.rollback(prepared, true), "handoff driver returned a null rollback stage"
            );
        } catch (final Throwable rollbackError) {
            this.finishFailed(prepared, unwrapped, rollbackError);
            return;
        }
        rollingBack.whenComplete((ignored, rollbackError) -> this.finishFailed(prepared, unwrapped, rollbackError));
    }

    private void finishFailed(
            final HandoffTarget<P> prepared,
            final Throwable switchError,
            final Throwable rollbackError
    ) {
        final HandoffException classified = new HandoffException(
                rollbackError == null ? HandoffException.Reason.SWITCH_FAILED : HandoffException.Reason.ROLLBACK_FAILED,
                rollbackError == null
                        ? "primary switch failed; original backend restored"
                        : "primary switch failed and rollback did not complete cleanly",
                switchError
        );
        if (rollbackError != null) {
            classified.addSuppressed(unwrap(rollbackError));
        }
        synchronized (this.lock) {
            this.failure = classified;
            this.state = HandoffState.FAILED;
        }
        this.result.completeExceptionally(classified);
    }

    private void failBeforeCommit(final HandoffException cause) {
        final HandoffTarget<P> staged;
        final ScheduledFuture<?> pendingDeadline;
        final BackendEndpoint endpoint;
        synchronized (this.lock) {
            if (this.result == null || this.result.isDone()
                    || this.state == HandoffState.ROLLING_BACK || this.state == HandoffState.CLOSED
                    || this.state == HandoffState.FAILED) {
                return;
            }
            if (this.state == HandoffState.SWITCHING || this.state == HandoffState.COMPLETED) {
                return;
            }
            this.failure = cause;
            this.state = HandoffState.ROLLING_BACK;
            staged = this.target;
            endpoint = this.attemptEndpoint;
            pendingDeadline = this.deadline;
            if (this.closeRequested && staged == null) {
                this.state = HandoffState.CLOSED;
                this.result.completeExceptionally(cause);
                this.abortDriverPrepare(endpoint);
                return;
            }
        }
        if (pendingDeadline != null) {
            pendingDeadline.cancel(false);
        }
        final AtomicBoolean finished = new AtomicBoolean();
        final Runnable finish = () -> {
            if (finished.compareAndSet(false, true)) {
                synchronized (this.lock) {
                    this.state = this.closeRequested ? HandoffState.CLOSED : HandoffState.FAILED;
                }
                this.result.completeExceptionally(cause);
            }
        };
        if (staged == null) {
            this.abortDriverPrepare(endpoint);
            finish.run();
            return;
        }
        try {
            this.driver.rollback(staged, false).whenComplete((ignored, error) -> {
                if (error != null) {
                    cause.addSuppressed(unwrap(error));
                }
                finish.run();
            });
        } catch (final Throwable error) {
            cause.addSuppressed(error);
            finish.run();
        }
    }

    private boolean isTerminal() {
        return this.state == HandoffState.COMPLETED || this.state == HandoffState.FAILED
                || this.state == HandoffState.CLOSED || this.state == HandoffState.ROLLING_BACK;
    }

    private void abortDriverPrepare(final BackendEndpoint endpoint) {
        if (endpoint == null) {
            return;
        }
        try {
            this.driver.abortPrepare(endpoint);
        } catch (final Throwable error) {
            error.printStackTrace();
        }
    }

    private static Throwable unwrap(final Throwable error) {
        if (error == null) {
            return null;
        }
        if (error instanceof CompletionException || error instanceof ExecutionException) {
            return error.getCause() == null ? error : unwrap(error.getCause());
        }
        return error;
    }
}
