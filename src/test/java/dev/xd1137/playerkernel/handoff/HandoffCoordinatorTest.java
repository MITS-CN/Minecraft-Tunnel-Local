package dev.xd1137.playerkernel.handoff;

import dev.xd1137.playerkernel.packet.ProtocolState;
import dev.xd1137.playerkernel.session.BackendEndpoint;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandoffCoordinatorTest {
    private static final BackendEndpoint A = new BackendEndpoint("127.0.0.1", 25565);
    private static final BackendEndpoint B = new BackendEndpoint("127.0.0.1", 25566);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void promotesOnlyAfterTargetReachesPlay() throws Exception {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 1);
        final CompletableFuture<HandoffTarget<String>> result = coordinator.start(B, TIMEOUT).toCompletableFuture();

        assertEquals(HandoffState.PREPARING, coordinator.state());
        driver.progress.accept(ProtocolState.HANDSHAKING);
        assertEquals(HandoffState.CONNECTING, coordinator.state());
        driver.progress.accept(ProtocolState.LOGIN);
        assertEquals(HandoffState.AUTHENTICATING, coordinator.state());
        driver.progress.accept(ProtocolState.CONFIGURATION);
        assertEquals(HandoffState.CONFIGURING, coordinator.state());
        driver.progress.accept(ProtocolState.STATUS);
        assertEquals(HandoffState.CONFIGURING, coordinator.state());
        driver.progress.accept(ProtocolState.PLAY);
        assertEquals(HandoffState.READY, coordinator.state());
        assertEquals(0, driver.switches.get());

        final FakeTarget target = new FakeTarget(B);
        driver.prepare.complete(target);
        assertEquals(HandoffState.SWITCHING, coordinator.state());
        assertEquals(1, driver.switches.get());
        assertFalse(result.isDone(), "commit must not be acknowledged before the driver attaches");

        driver.commit.complete(null);
        assertSame(target, result.get(1, TimeUnit.SECONDS));
        assertEquals(HandoffState.COMPLETED, coordinator.state());
        assertTrue(coordinator.failure().isEmpty());
        assertEquals(0, driver.rollbacks.get());
    }

    @Test
    void prepareFailureNeverTouchesPrimary() {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 2);
        final CompletableFuture<HandoffTarget<String>> result = coordinator.start(B, TIMEOUT).toCompletableFuture();
        driver.prepare.completeExceptionally(new IllegalStateException("login rejected"));

        final CompletionException error = assertThrows(CompletionException.class, result::join);
        final HandoffException failure = assertInstanceOf(HandoffException.class, error.getCause());
        assertEquals(HandoffException.Reason.TARGET_CONNECT_FAILED, failure.reason());
        assertEquals(HandoffState.FAILED, coordinator.state());
        assertEquals(0, driver.switches.get());
        assertEquals(0, driver.rollbacks.get());
    }

    @Test
    void commitFailureRollsBackAsAttachedAndReportsSwitchFailed() {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 3);
        final CompletableFuture<HandoffTarget<String>> result = coordinator.start(B, TIMEOUT).toCompletableFuture();
        final FakeTarget target = new FakeTarget(B);
        driver.prepare.complete(target);
        driver.commit.completeExceptionally(new IllegalStateException("wire rejected"));

        assertEquals(HandoffState.ROLLING_BACK, coordinator.state());
        assertEquals(1, driver.rollbacks.get());
        assertSame(target, driver.rollbackTarget);
        assertTrue(driver.rollbackAttached);
        driver.rollback.complete(null);

        final CompletionException error = assertThrows(CompletionException.class, result::join);
        final HandoffException failure = assertInstanceOf(HandoffException.class, error.getCause());
        assertEquals(HandoffException.Reason.SWITCH_FAILED, failure.reason());
        assertEquals(HandoffState.FAILED, coordinator.state());
    }

    @Test
    void rollbackFailureIsNotReportedAsRestored() {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 4);
        final CompletableFuture<HandoffTarget<String>> result = coordinator.start(B, TIMEOUT).toCompletableFuture();
        driver.prepare.complete(new FakeTarget(B));
        driver.commit.completeExceptionally(new IllegalStateException("wire rejected"));
        driver.rollback.completeExceptionally(new IllegalStateException("old socket gone"));

        final CompletionException error = assertThrows(CompletionException.class, result::join);
        final HandoffException failure = assertInstanceOf(HandoffException.class, error.getCause());
        assertEquals(HandoffException.Reason.ROLLBACK_FAILED, failure.reason());
        assertEquals(HandoffState.FAILED, coordinator.state());
    }

    @Test
    void timeoutRejectsLateTargetWithoutPromotion() throws Exception {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 5);
        final CompletableFuture<HandoffTarget<String>> result = coordinator
                .start(B, Duration.ofMillis(40)).toCompletableFuture();
        final ExecutionException error = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        final HandoffException failure = assertInstanceOf(HandoffException.class, error.getCause());
        assertEquals(HandoffException.Reason.TARGET_TIMEOUT, failure.reason());
        assertEquals(HandoffState.FAILED, coordinator.state());

        final FakeTarget late = new FakeTarget(B);
        driver.prepare.complete(late);
        assertTrue(driver.lateRollback.await(2, TimeUnit.SECONDS));
        assertSame(late, driver.rollbackTarget);
        assertFalse(driver.rollbackAttached);
        assertEquals(0, driver.switches.get());
        assertEquals(0, driver.commitCalls.get());
        assertEquals(1, driver.abortCalls.get(), "timeout must release driver-side preparation resources");
    }

    @Test
    void cancelDuringPrepareClosesLateTargetOnce() throws Exception {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 6);
        final CompletableFuture<HandoffTarget<String>> result = coordinator.start(B, TIMEOUT).toCompletableFuture();
        final FakeTarget target = new FakeTarget(B);
        coordinator.cancel().toCompletableFuture().join();
        driver.prepare.complete(target);
        assertTrue(driver.lateRollback.await(2, TimeUnit.SECONDS));

        final CompletionException error = assertThrows(CompletionException.class, result::join);
        assertEquals(HandoffException.Reason.CLIENT_CLOSED,
                assertInstanceOf(HandoffException.class, error.getCause()).reason());
        assertEquals(HandoffState.CLOSED, coordinator.state());
        assertEquals(1, driver.rollbacks.get());
        assertEquals(1, driver.abortCalls.get(), "cancel must release driver-side preparation resources");
        assertFalse(driver.rollbackAttached);
        assertEquals(0, driver.switches.get());
        assertTrue(coordinator.cancel().toCompletableFuture().isDone());
        assertEquals(1, driver.rollbacks.get());
    }

    @Test
    void attemptIsSingleUseAndCancellableBeforeTargetExists() {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 7);
        final CompletableFuture<HandoffTarget<String>> first = coordinator.start(B, TIMEOUT).toCompletableFuture();
        final CompletableFuture<HandoffTarget<String>> second = coordinator.start(A, TIMEOUT).toCompletableFuture();
        assertEquals(HandoffException.Reason.CONCURRENT_ATTEMPT,
                assertInstanceOf(HandoffException.class, assertThrows(CompletionException.class, second::join).getCause())
                        .reason());
        coordinator.cancel().toCompletableFuture().join();
        assertSame(HandoffException.Reason.CLIENT_CLOSED,
                assertInstanceOf(HandoffException.class, assertThrows(CompletionException.class, first::join).getCause())
                        .reason());
        assertEquals(1, driver.prepareCalls.get());
        assertEquals(HandoffState.CLOSED, coordinator.state());
    }

    @Test
    void repeatedSuccessfulSessionCannotBeRestartedOrCancelledAway() throws Exception {
        final FakeDriver driver = new FakeDriver();
        final HandoffCoordinator<String> coordinator = new HandoffCoordinator<>(driver, 8);
        final CompletableFuture<HandoffTarget<String>> result = coordinator.start(B, TIMEOUT).toCompletableFuture();
        driver.prepare.complete(new FakeTarget(B));
        driver.commit.complete(null);
        result.get(1, TimeUnit.SECONDS);
        coordinator.cancel().toCompletableFuture().join();
        assertEquals(HandoffState.COMPLETED, coordinator.state());
        final CompletableFuture<HandoffTarget<String>> again = coordinator.start(B, TIMEOUT).toCompletableFuture();
        assertEquals(HandoffException.Reason.CONCURRENT_ATTEMPT,
                assertInstanceOf(HandoffException.class, assertThrows(CompletionException.class, again::join).getCause())
                        .reason());
        assertEquals(1, driver.prepareCalls.get());
        assertEquals(0, driver.rollbacks.get());
    }

    private static final class FakeTarget implements HandoffTarget<String> {
        final BackendEndpoint endpoint;
        final AtomicInteger closes = new AtomicInteger();
        final List<String> labels = new ArrayList<>();

        private FakeTarget(final BackendEndpoint endpoint) {
            this.endpoint = endpoint;
        }

        @Override
        public BackendEndpoint endpoint() {
            return this.endpoint;
        }

        @Override
        public java.util.concurrent.CompletionStage<Void> closeAsync() {
            this.closes.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
    }

    private static final class FakeDriver implements HandoffDriver<String> {
        final CompletableFuture<FakeTarget> prepare = new CompletableFuture<>();
        final CompletableFuture<Void> commit = new CompletableFuture<>();
        final CompletableFuture<Void> rollback = new CompletableFuture<>();
        final CountDownLatch lateRollback = new CountDownLatch(1);
        final AtomicInteger prepareCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicInteger switches = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final AtomicInteger abortCalls = new AtomicInteger();
        volatile Consumer<ProtocolState> progress;
        volatile HandoffTarget<String> rollbackTarget;
        volatile boolean rollbackAttached;

        @Override
        public java.util.concurrent.CompletionStage<? extends HandoffTarget<String>> prepare(
                final BackendEndpoint target, final Consumer<ProtocolState> progress
        ) {
            this.prepareCalls.incrementAndGet();
            this.progress = progress;
            return this.prepare;
        }

        @Override
        public java.util.concurrent.CompletionStage<Void> switchPrimary(final HandoffTarget<String> target) {
            this.switches.incrementAndGet();
            this.commitCalls.incrementAndGet();
            return this.commit;
        }

        @Override
        public java.util.concurrent.CompletionStage<Void> rollback(final HandoffTarget<String> target, final boolean attached) {
            this.rollbacks.incrementAndGet();
            this.rollbackTarget = target;
            this.rollbackAttached = attached;
            if (this.commitCalls.get() == 0) {
                // A rejected/timeout attempt may clean up asynchronously; its late
                // target is the interesting case for the timeout test.
                this.lateRollback.countDown();
                return CompletableFuture.completedFuture(null);
            }
            return this.rollback;
        }

        @Override
        public void abortPrepare(final BackendEndpoint target) {
            this.abortCalls.incrementAndGet();
        }
    }
}
