package com.zrlog.business.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

import com.zrlog.business.plugin.StaticGenerationBudget;
import com.zrlog.util.ExecutionDeadline;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class StaticRefreshQueueTest {
    private final StaticRefreshQueue queue = new StaticRefreshQueue();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    private boolean hold() throws InterruptedException {
        entered.countDown();
        assertTrue(release.await(5, SECONDS));
        return true;
    }

    @Test
    public void refreshesBlockedByScheduledWorkSkipEvenTheFirstUnstartedVersion() throws Exception {
        var invoked = new AtomicInteger();
        var budget = new StaticGenerationBudget(ExecutionDeadline.afterMillis(5000), () -> {});
        var results = new java.util.ArrayList<CompletableFuture<Boolean>>();
        queue.withinBudget(
                budget,
                () -> {
                    for (long version = 1; version <= 10; version++) {
                        long snapshot = version;
                        results.add(
                                queue.submit(
                                        version,
                                        () -> {
                                            invoked.incrementAndGet();
                                            return snapshot == 10;
                                        },
                                        10000));
                    }
                    return null;
                });
        for (var result : results) assertTrue(result.get(3, SECONDS));
        assertEquals(1, invoked.get());
    }

    @Test
    public void coveredVersionsSkipGenerationButStillWaitForDelivery() throws Exception {
        var first = queue.submit(5L, this::hold, 10000);
        assertTrue(entered.await(3, SECONDS));
        var same = queue.submit(5L, () -> false, 10000);
        var late = queue.submit(4L, () -> false, 10000);
        assertTrue(first.cancel(true));
        assertFalse(same.isDone());
        assertFalse(late.isDone());
        release.countDown();
        assertTrue(same.get(3, SECONDS));
        assertTrue(late.get(3, SECONDS));
        assertTrue(queue.submit(5L, () -> false, 10000).get(3, SECONDS));
        assertFalse(queue.submit(null, () -> false, 10000).get(3, SECONDS));
    }

    @Test
    public void newestPendingRefreshSurvivesFailureAndIndependentCancellations() throws Exception {
        var first =
                queue.submit(
                        1L,
                        () -> {
                            hold();
                            throw new IllegalStateException("failed");
                        },
                        10000);
        assertTrue(entered.await(3, SECONDS));
        var invoked = new AtomicInteger();
        var cancelled = queue.submit(2L, () -> false, 10000);
        var latest = queue.submit(4L, () -> invoked.incrementAndGet() == 1, 10000);
        var older = queue.submit(3L, () -> false, 10000);
        var manual = queue.submit(null, () -> false, 10000);
        assertTrue(cancelled.cancel(true));
        assertFalse(latest.isDone());
        release.countDown();
        assertTrue(
                assertThrows(ExecutionException.class, () -> first.get(3, SECONDS)).getCause()
                        instanceof IllegalStateException);
        for (var result : java.util.List.of(latest, older, manual))
            assertTrue(result.get(3, SECONDS));
        assertTrue(cancelled.isCancelled());
        assertEquals(1, invoked.get());
    }

    @Test
    public void expiredPendingRunNeverExecutesAndLastCancellationInterruptsWorker()
            throws Exception {
        var interrupted = new CountDownLatch(1);
        var stale = new AtomicInteger();
        var first =
                queue.submit(
                        1L,
                        () -> {
                            try {
                                return hold();
                            } catch (InterruptedException e) {
                                interrupted.countDown();
                                throw e;
                            }
                        },
                        10000);
        assertTrue(entered.await(3, SECONDS));
        var expired = queue.submit(2L, () -> stale.incrementAndGet() == 1, 10);
        assertTrue(
                assertThrows(ExecutionException.class, () -> expired.get(3, SECONDS)).getCause()
                        instanceof TimeoutException);
        assertTrue(first.cancel(true));
        assertTrue(interrupted.await(3, SECONDS));
        assertTrue(queue.submit(null, () -> true, 10000).get(3, SECONDS));
        assertEquals(0, stale.get());
    }

    @Test
    public void scheduledWorkWaitsOnlyWithinBudgetAndRunsInline() throws Exception {
        var active = queue.submit(1L, this::hold, 10000);
        assertTrue(entered.await(3, SECONDS));
        var budget = new StaticGenerationBudget(ExecutionDeadline.afterMillis(20), () -> {});
        try {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            queue.withinBudget(
                                    budget,
                                    () -> {
                                        throw new AssertionError("concurrent publication");
                                    }));
        } finally {
            release.countDown();
        }
        assertTrue(active.get(3, SECONDS));
        var owner = Thread.currentThread();
        queue.withinBudget(
                new StaticGenerationBudget(ExecutionDeadline.afterMillis(3000), () -> {}),
                () -> {
                    assertSame(owner, Thread.currentThread());
                    return null;
                });
    }
}
