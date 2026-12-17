package com.miller;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class BlockingAggregator implements Aggregator {
    @FunctionalInterface
    interface PriceGetter {
        PriceResult get(PriceKey key, long searchId, Duration timeout) throws InterruptedException;
    }

    private final Object lifecycleLock = new Object();
    private final PriceGetter client;
    private final Set<String> airlines;
    private final AirlineLimiter limiter;
    private final Duration finishReserve;
    private final int retries;
    private final long retryMinNanos;
    private final Stage2Diagnostics metrics;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor scheduler;
    private final ExecutorService coordinator;
    private final Set<RunningSearch> active = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private boolean closing;

    public BlockingAggregator(Kit kit) {
        this(kit, kit.client()::get);
    }

    BlockingAggregator(Kit kit, PriceGetter client) {
        int poolSize = kit.intOption("pool", 200);
        if (poolSize <= 0) {
            throw new IllegalArgumentException("pool must be positive");
        }

        finishReserve = Duration.ofMillis(nonNegativeOption(kit, "finishReserveMs", 10));
        retries = nonNegativeOption(kit, "retries", 2);
        retryMinNanos = TimeUnit.MILLISECONDS.toNanos(nonNegativeOption(kit, "retryMinMs", 20));
        metrics = new Stage2Diagnostics(nonNegativeOption(kit, "diagnostics", 0) != 0);
        this.client = java.util.Objects.requireNonNull(client);
        airlines = Set.copyOf(kit.limits().keySet());
        limiter = new AirlineLimiter(kit.limits());

        workers = new ThreadPoolExecutor(poolSize, poolSize, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), Thread.ofPlatform().name("blocking-price-", 0).factory());
        scheduler = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().name("blocking-deadline-", 0).factory());
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        coordinator = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("blocking-finish-", 0).factory());
    }

    private static int nonNegativeOption(Kit kit, String name, int fallback) {
        int value = kit.intOption(name, fallback);
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be non-negative");
        }

        return value;
    }

    @Override
    public CompletableFuture<Answer> search(Search search) {
        synchronized (lifecycleLock) {
            if (closing) {
                return CompletableFuture.failedFuture(new IllegalStateException("aggregator is closed"));
            }

            RunningSearch running = new RunningSearch(search);
            for (PriceKey key : running.context.getPlan().getDependencies().keySet()) {
                if (!airlines.contains(key.airline())) {
                    return CompletableFuture.failedFuture(
                            new IllegalArgumentException("unknown airline " + key.airline()));
                }
            }

            active.add(running);
            metrics.increment("searches");
            CompletableFuture<Answer> answer = running.context.getFuture();
            answer.whenComplete((value, error) -> {
                active.remove(running);
            });

            running.start();

            return answer.copy();
        }
    }

    @Override
    public void close() {
        List<RunningSearch> stopping;
        boolean ownsClose;

        synchronized (lifecycleLock) {
            ownsClose = !closing;
            closing = true;
            stopping = List.copyOf(active);
        }

        if (!ownsClose) {
            closed.join();
            return;
        }

        try {
            for (RunningSearch search : stopping) {
                search.requestFinish();
            }

            CompletableFuture<?>[] cleaned = stopping.stream()
                    .map(search -> search.context.getFuture().handle((answer, error) -> null))
                    .toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(cleaned).join();

            // Keep workers/coordinator alive until all requests have acknowledged cleanup.
            scheduler.shutdownNow();
            workers.shutdown();
            coordinator.shutdown();

            workers.close();
            coordinator.close();
            scheduler.close();
            metrics.print("blocking", workers.getCorePoolSize());

            closed.complete(null);
        }
        catch (RuntimeException | Error error) {
            closed.completeExceptionally(error);
            throw error;
        }
    }

    private final class RunningSearch {
        private final Stage2SearchContext context;
        private final AtomicBoolean finishRequested = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> timer = new AtomicReference<>();

        private RunningSearch(Search search) {
            context = new Stage2SearchContext(search, finishReserve);
        }

        private void start() {
            List<PriceTask> tasks = new ArrayList<>();

            // Register every key before starting workers or the timer, including queued tasks.
            for (PriceKey key : context.getPlan().getDependencies().keySet()) {
                PriceTask task = new PriceTask(this, key);
                task.request = context.register(key, ignored -> {
                    task.cancel();
                });

                if (task.request == null) {
                    break;
                }

                tasks.add(task);
            }

            ScheduledFuture<?> deadline = scheduler.schedule(() -> {
                metrics.duration("timerLag", System.nanoTime() - context.getStopNanos());
                requestFinish();
            },
                    context.getRemainingNanos(), TimeUnit.NANOSECONDS);
            timer.set(deadline);

            if (finishRequested.get()) {
                deadline.cancel(false);
            }

            for (PriceTask task : tasks) {
                boolean submitted = task.request.tryRun(() -> {
                    task.queuedAt = System.nanoTime();
                    workers.execute(task.future);
                });

                if (!submitted) {
                    task.cancel();
                }
            }

            if (context.allRequestsCompleted() || context.getRemainingNanos() == 0) {
                requestFinish();
            }
        }

        private void requestFinish() {
            if (!finishRequested.compareAndSet(false, true)) {
                return;
            }

            ScheduledFuture<?> deadline = timer.get();
            if (deadline != null) {
                deadline.cancel(false);
            }

            // Scheduler and price workers never wait for cancellation acknowledgments.
            long queuedAt = System.nanoTime();
            coordinator.execute(() -> {
                metrics.duration("finishQueue", System.nanoTime() - queuedAt);
                context.finish();
            });
        }
    }

    private final class PriceTask {
        private final Object taskLock = new Object();
        private final RunningSearch search;
        private final PriceKey key;
        private final FutureTask<Void> future;
        private Stage2SearchContext.Request request;
        private boolean started;
        private boolean cleaned;
        private long queuedAt = System.nanoTime();

        private PriceTask(RunningSearch search, PriceKey key) {
            this.search = search;
            this.key = key;
            future = new FutureTask<>(this::run, null);
        }

        private void cancel() {
            boolean acknowledgeQueued;

            synchronized (taskLock) {
                if (cleaned) {
                    return;
                }

                future.cancel(true);
                acknowledgeQueued = !started;

                if (acknowledgeQueued) {
                    cleaned = true;
                    metrics.duration("workerQueueCancelled", System.nanoTime() - queuedAt);
                    metrics.increment("queuedCancelled");
                }
                else {
                    metrics.increment("workerInterrupts");
                }
            }

            workers.remove(future);

            if (acknowledgeQueued) {
                request.complete(PriceResult.TIMEOUT);
                checkFinished();
            }
        }

        private void run() {
            synchronized (taskLock) {
                if (cleaned) {
                    return;
                }

                started = true;
            }

            PriceResult reply = PriceResult.TIMEOUT;
            Throwable failure = null;
            long startedAt = System.nanoTime();
            metrics.duration("workerQueue", startedAt - queuedAt);
            metrics.workerStarted();

            try {
                reply = fetch();
            }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            catch (RuntimeException | Error error) {
                failure = error;
            }
            finally {
                metrics.workerFinished(System.nanoTime() - startedAt);

                synchronized (taskLock) {
                    cleaned = true;
                }

                // fetch has exited get and released its permit. Future.cancel alone is not this ACK.
                if (failure == null) {
                    request.complete(reply);
                }
                else {
                    request.fail(failure);
                    search.requestFinish();
                }

                checkFinished();
            }
        }

        private PriceResult fetch() throws InterruptedException {
            PriceResult reply = PriceResult.TIMEOUT;

            for (int attempt = 0; ; attempt++) {
                if (!canAttempt()) {
                    return reply;
                }

                try (AirlineLimiter.Permit permit = acquirePermit()) {
                    if (permit == null || !canAttempt()) {
                        return reply;
                    }

                    long remaining = search.context.getRemainingNanos();
                    if (remaining == 0 || Thread.currentThread().isInterrupted()
                            || (attempt > 0 && remaining <= retryMinNanos)) {
                        return reply;
                    }

                    if (attempt > 0) {
                        metrics.increment("retries");
                    }

                    long startedAt = System.nanoTime();

                    try {
                        reply = client.get(key, search.context.getPlan().getSearch().id(), Duration.ofNanos(remaining));
                    }
                    finally {
                        metrics.attempt(key.airline(), System.nanoTime() - startedAt);
                    }
                }

                if (reply.kind() == PriceResult.Kind.LIMIT) {
                    throw new IllegalStateException("airline limit exceeded for " + key.airline());
                }

                if (reply.kind() != PriceResult.Kind.ERR || attempt >= retries
                        || search.context.getRemainingNanos() <= retryMinNanos) {
                    return reply;
                }
            }
        }

        private AirlineLimiter.Permit acquirePermit() throws InterruptedException {
            long startedAt = System.nanoTime();

            try {
                return limiter.acquireUntil(key.airline(), search.context.getStopNanos());
            }
            finally {
                metrics.airlineWait(key.airline(), System.nanoTime() - startedAt);
            }
        }

        private boolean canAttempt() {
            return !Thread.currentThread().isInterrupted()
                    && !search.finishRequested.get()
                    && search.context.getState() == Stage2SearchContext.State.RUNNING
                    && search.context.getRemainingNanos() > 0;
        }

        private void checkFinished() {
            if (search.context.allRequestsCompleted()) {
                search.requestFinish();
            }
        }
    }
}
