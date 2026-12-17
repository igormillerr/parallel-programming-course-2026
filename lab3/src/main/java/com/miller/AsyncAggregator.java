package com.miller;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

public final class AsyncAggregator implements Aggregator {
    @FunctionalInterface
    interface PriceStarter {
        PriceCall start(PriceKey key, long searchId);
    }

    public record DispatcherStats(long tasks, double meanQueueMs, double maxQueueMs) {
    }

    private final Object lifecycleLock = new Object();
    private final PriceStarter client;
    private final AirlineLimiter limiter;
    private final Map<String, AirlineQueue> airlines = new LinkedHashMap<>();
    private final Duration finishReserve;
    private final int retries;
    private final long retryMinNanos;
    private final boolean diagnostics;
    private final Stage2Diagnostics metrics;
    private final ThreadPoolExecutor dispatcher;
    private final ScheduledThreadPoolExecutor scheduler;
    private final Set<RunningSearch> active = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private final LongAdder dispatchedTasks = new LongAdder();
    private final LongAdder queueNanos = new LongAdder();
    private final LongAccumulator maxQueueNanos = new LongAccumulator(Long::max, 0);
    private boolean closing;

    public AsyncAggregator(Kit kit) {
        this(kit, kit.client()::getAsync);
    }

    AsyncAggregator(Kit kit, PriceStarter client) {
        this.client = Objects.requireNonNull(client);
        limiter = new AirlineLimiter(kit.limits());
        finishReserve = Duration.ofMillis(nonNegativeOption(kit, "finishReserveMs", 10));
        retries = nonNegativeOption(kit, "retries", 2);
        retryMinNanos = TimeUnit.MILLISECONDS.toNanos(nonNegativeOption(kit, "retryMinMs", 20));
        diagnostics = nonNegativeOption(kit, "diagnostics", 0) != 0;
        metrics = new Stage2Diagnostics(diagnostics);

        for (String airline : kit.limits().keySet()) {
            airlines.put(airline, new AirlineQueue(airline));
        }

        dispatcher = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), Thread.ofPlatform().name("async-dispatch-", 0).factory());
        scheduler = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().name("async-deadline-", 0).factory());
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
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
                if (!airlines.containsKey(key.airline())) {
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

            dispatcher.execute(running.startTask);

            ScheduledFuture<?> timer = scheduler.schedule(() -> {
                metrics.duration("timerLag", System.nanoTime() - running.context.getStopNanos());
                running.requestFinish();
            },
                    running.context.getRemainingNanos(), TimeUnit.NANOSECONDS);
            running.timer.set(timer);

            if (running.finishRequested.get()) {
                timer.cancel(false);
            }

            return answer.copy();
        }
    }

    public DispatcherStats getDispatcherStats() {
        long count = dispatchedTasks.sum();
        double mean = count == 0 ? 0 : queueNanos.sum() / (double) count / 1_000_000;

        return new DispatcherStats(count, mean, maxQueueNanos.get() / 1_000_000.0);
    }

    private Runnable measured(Runnable action) {
        long queuedAt = System.nanoTime();

        return () -> {
            long delay = System.nanoTime() - queuedAt;
            dispatchedTasks.increment();
            queueNanos.add(delay);
            maxQueueNanos.accumulate(delay);

            long startedAt = System.nanoTime();

            try {
                action.run();
            }
            finally {
                metrics.duration("dispatcherBusy", System.nanoTime() - startedAt);
            }
        };
    }

    private void dispatch(Runnable action) {
        dispatcher.execute(measured(action));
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

            scheduler.shutdownNow();
            dispatcher.shutdown();
            dispatcher.close();
            scheduler.close();

            if (diagnostics) {
                DispatcherStats stats = getDispatcherStats();
                System.out.printf(java.util.Locale.ROOT,
                        "async dispatcher: tasks=%d meanQueueMs=%.3f maxQueueMs=%.3f%n",
                        stats.tasks(), stats.meanQueueMs(), stats.maxQueueMs());
            }

            metrics.print("async", 1);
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
        private final Runnable startTask;

        private RunningSearch(Search search) {
            context = new Stage2SearchContext(search, finishReserve);
            startTask = measured(this::start);
        }

        private void start() {
            if (finishRequested.get()) {
                return;
            }

            List<PriceTask> tasks = new ArrayList<>();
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

            for (PriceTask task : tasks) {
                task.airline.enqueue(task);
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

            long queuedAt = System.nanoTime();
            dispatch(() -> {
                metrics.duration("finishQueue", System.nanoTime() - queuedAt);
                dispatcher.remove(startTask);
                context.finish();
            });
        }
    }

    private final class AirlineQueue {
        private final String airline;
        private final ArrayDeque<PriceTask> waiting = new ArrayDeque<>();
        private boolean drainScheduled;

        private AirlineQueue(String airline) {
            this.airline = airline;
        }

        private void enqueue(PriceTask task) {
            task.queuedAt = System.nanoTime();
            waiting.addLast(task);
            wake();
        }

        private void wake() {
            if (drainScheduled || waiting.isEmpty()) {
                return;
            }

            drainScheduled = true;
            dispatch(this::drain);
        }

        private void drain() {
            drainScheduled = false;

            while (!waiting.isEmpty()) {
                PriceTask task = waiting.getFirst();
                if (!task.canStart()) {
                    waiting.removeFirst();
                    task.recordWait();
                    metrics.increment("queuedCancelled");
                    task.complete(PriceResult.TIMEOUT, null);
                    continue;
                }

                AirlineLimiter.Permit permit = limiter.tryAcquire(airline);
                if (permit == null) {
                    return;
                }

                waiting.removeFirst();
                task.recordWait();
                task.launch(permit);
            }
        }
    }

    private final class PriceTask {
        private final RunningSearch search;
        private final PriceKey key;
        private final AirlineQueue airline;
        private Stage2SearchContext.Request request;
        private Attempt attempt;
        private int attempts;
        private boolean done;
        private long queuedAt;

        private PriceTask(RunningSearch search, PriceKey key) {
            this.search = search;
            this.key = key;
            airline = airlines.get(key.airline());
        }

        private boolean canStart() {
            long remaining = search.context.getRemainingNanos();

            return !done && !search.finishRequested.get()
                    && search.context.getState() == Stage2SearchContext.State.RUNNING
                    && remaining > 0 && (attempts == 0 || remaining > retryMinNanos);
        }

        private void recordWait() {
            metrics.airlineWait(key.airline(), System.nanoTime() - queuedAt);
        }

        private void launch(AirlineLimiter.Permit permit) {
            if (!canStart()) {
                permit.close();
                complete(PriceResult.TIMEOUT, null);
                return;
            }

            Attempt current = new Attempt(this, permit);
            attempt = current;

            try {
                boolean launched = request.tryRun(() -> {
                    attempts++;
                    if (attempts > 1) {
                        metrics.increment("retries");
                    }

                    current.startedAt = System.nanoTime();
                    current.call = Objects.requireNonNull(
                            client.start(key, search.context.getPlan().getSearch().id()));
                    current.call.future().whenComplete(current::enqueueReply);
                });

                if (!launched) {
                    current.finish(PriceResult.TIMEOUT, null);
                }
            }
            catch (RuntimeException | Error error) {
                current.finish(null, error);
            }
        }

        private void cancel() {
            if (done) {
                return;
            }

            if (attempt == null) {
                if (airline.waiting.remove(this)) {
                    recordWait();
                    metrics.increment("queuedCancelled");
                }

                complete(PriceResult.TIMEOUT, null);
                return;
            }

            attempt.cancelRequested = true;
            metrics.increment("cancelCalls");

            try {
                // Its callback only enqueues work. That work cannot run until cancel returns.
                attempt.call.cancel();
            }
            catch (RuntimeException | Error error) {
                attempt.finish(null, error);
            }
        }

        private void complete(PriceResult reply, Throwable error) {
            if (done) {
                return;
            }

            done = true;

            if (error == null) {
                request.complete(reply);
            }
            else {
                request.fail(error);
                search.requestFinish();
            }

            if (search.context.allRequestsCompleted()) {
                search.requestFinish();
            }
        }
    }

    private final class Attempt {
        private final PriceTask task;
        private final AirlineLimiter.Permit permit;
        private PriceCall call;
        private boolean cancelRequested;
        private volatile boolean done;
        private long startedAt;

        private Attempt(PriceTask task, AirlineLimiter.Permit permit) {
            this.task = task;
            this.permit = permit;
        }

        private void enqueueReply(PriceResult reply, Throwable error) {
            if (done) {
                return;
            }

            try {
                long queuedAt = System.nanoTime();
                dispatch(() -> {
                    metrics.duration("callbackQueue", System.nanoTime() - queuedAt);
                    finish(reply, error);
                });
            }
            catch (RejectedExecutionException rejected) {
                // A failed send/cancel can leave a late callback after its failure was already ACKed.
                if (!done) {
                    throw rejected;
                }
            }
        }

        private void finish(PriceResult reply, Throwable error) {
            if (done) {
                return;
            }

            done = true;
            if (startedAt != 0) {
                metrics.attempt(task.key.airline(), System.nanoTime() - startedAt);
            }

            permit.close();
            task.attempt = null;

            if (error instanceof CompletionException && error.getCause() != null) {
                error = error.getCause();
            }

            if (error instanceof CancellationException && cancelRequested) {
                error = null;
                reply = PriceResult.TIMEOUT;
            }

            if (error == null && reply == null) {
                error = new IllegalStateException("airline returned no result for " + task.key);
            }

            if (error == null && reply.kind() == PriceResult.Kind.LIMIT) {
                error = new IllegalStateException("airline limit exceeded for " + task.key.airline());
            }

            if (error == null && reply.kind() == PriceResult.Kind.ERR
                    && task.attempts <= retries && task.canStart()) {
                task.airline.enqueue(task);
            }
            else {
                task.complete(reply, error);
            }

            task.airline.wake();
        }
    }
}
