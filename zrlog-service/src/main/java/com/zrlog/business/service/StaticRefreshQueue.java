package com.zrlog.business.service;

import com.zrlog.business.plugin.StaticGenerationBudget;
import com.zrlog.util.ThreadUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** One publisher per site. Only the newest uncovered snapshot needs another export. */
final class StaticRefreshQueue {
    private final ReentrantLock delivery = new ReentrantLock(true);
    private Run active;
    private Run pending;
    private Long delivered;

    private static final class Run {
        final List<CompletableFuture<Boolean>> waiters = new ArrayList<>();
        Callable<Boolean> action;
        Long version;
        Thread worker;
        boolean started;
    }

    synchronized CompletableFuture<Boolean> submit(
            Long version, Callable<Boolean> action, long timeoutMillis) {
        if (version != null) {
            if (delivered != null && delivered >= version)
                return CompletableFuture.completedFuture(true);
            if (active != null
                    && !active.waiters.isEmpty()
                    && active.version != null
                    && active.version >= version) return subscribe(active, timeoutMillis);
        }
        // A scheduled job may still be holding the delivery lock. Until we actually
        // start, even the first queued snapshot can be replaced by a newer one.
        Run run;
        if (active != null && !active.started && !active.waiters.isEmpty()) {
            run = active;
        } else {
            if (pending == null) pending = new Run();
            run = pending;
        }
        // A manual sync must not displace the pending data/plugin refresh. Concurrent
        // refreshes can also finish their database reads in a different order.
        if (run.version == null || (version != null && version >= run.version)) {
            run.action = action;
            run.version = version;
        }
        var waiter = subscribe(run, timeoutMillis);
        if (active == null) promote();
        return waiter;
    }

    private CompletableFuture<Boolean> subscribe(Run run, long timeoutMillis) {
        CompletableFuture<Boolean> waiter = new CompletableFuture<>();
        run.waiters.add(waiter);
        waiter.whenComplete(
                (result, error) -> {
                    if (error != null) detach(run, waiter);
                });
        return waiter.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private synchronized void detach(Run run, CompletableFuture<Boolean> waiter) {
        if (run != active && run != pending) return;
        run.waiters.remove(waiter);
        if (!run.waiters.isEmpty()) return;
        if (run == pending) pending = null;
        else run.worker.interrupt();
    }

    private void promote() {
        Run run = pending;
        active = run;
        pending = null;
        if (run == null) return;
        run.worker = ThreadUtils.unstarted(() -> execute(run));
        run.worker.start();
    }

    private void execute(Run run) {
        boolean generated = false;
        Throwable failure = null;
        try {
            delivery.lockInterruptibly();
            try {
                synchronized (this) {
                    run.waiters.removeIf(CompletableFuture::isDone);
                    if (run.waiters.isEmpty() || Thread.currentThread().isInterrupted()) return;
                    run.started = true;
                }
                generated = run.action.call();
            } finally {
                delivery.unlock();
            }
        } catch (Throwable error) {
            failure = error;
        } finally {
            synchronized (this) {
                if (generated && run.version != null && !run.waiters.isEmpty())
                    delivered = run.version;
                promote();
            }
            // Completing receipts can run arbitrary callbacks. Never hold the queue monitor here.
            for (var waiter : run.waiters) {
                if (failure == null) waiter.complete(generated);
                else waiter.completeExceptionally(failure);
            }
        }
        if (failure instanceof Error) throw (Error) failure;
    }

    /** Scheduled jobs cannot share another caller's authority, deadline or worker. */
    void withinBudget(StaticGenerationBudget budget, Callable<Void> action) throws Exception {
        budget.check();
        if (!delivery.tryLock(budget.remainingMillis(), TimeUnit.MILLISECONDS))
            throw new IllegalStateException("Static delivery is busy");
        try {
            budget.check();
            action.call();
        } finally {
            delivery.unlock();
        }
    }
}
