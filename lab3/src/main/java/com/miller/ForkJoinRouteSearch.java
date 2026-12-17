package com.miller;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.atomic.LongAdder;

public final class ForkJoinRouteSearch implements Stage1Searcher {
    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final boolean PRINT_METRICS = Boolean.getBoolean("stage1.metrics");

    private final Schedule schedule;
    private final ScheduleIndex index;
    private final SequentialRouteSearch kernel;
    private final ForkJoinPool pool;
    private final int threshold;

    public ForkJoinRouteSearch(Schedule schedule, ScheduleIndex index, int threadCount, int threshold) {
        if (threadCount <= 0) {
            throw new IllegalArgumentException("threadCount must be positive");
        }

        if (threshold <= 0) {
            throw new IllegalArgumentException("threshold must be positive");
        }
        this.schedule = schedule;
        this.index = index;
        this.kernel = new SequentialRouteSearch(schedule, index);
        this.pool = new ForkJoinPool(threadCount);
        this.threshold = threshold;
    }

    @Override
    public Stage1SearchResult search(String fromCode, String toCode, int day) {
        int from = schedule.airportId(fromCode);
        int to = schedule.airportId(toCode);
        if (from < 0 || to < 0) {
            throw new IllegalArgumentException("Unknown airport");
        }

        int dayStart = day * MINUTES_PER_DAY;
        int dayEnd = dayStart + MINUTES_PER_DAY;

        int firstFlightBegin = index.lowerBound(from, dayStart);
        int firstFlightEnd = index.lowerBound(from, dayEnd);

        ConcurrentHashMap<String, WorkerMetrics> metrics = PRINT_METRICS
                ? new ConcurrentHashMap<>()
                : null;
        SearchTask rootTask = new SearchTask(from, to, firstFlightBegin, firstFlightEnd, metrics);

        Stage1SearchResult result = pool.invoke(rootTask);
        if (metrics != null) {
            System.err.printf(
                    Locale.ROOT,
                    "forkjoin %s -> %s day=%d firstFlights=%d threshold=%d workers=%d%n",
                    fromCode,
                    toCode,
                    day,
                    firstFlightEnd - firstFlightBegin,
                    threshold,
                    metrics.size()
            );

            metrics.keySet()
                    .stream()
                    .sorted()
                    .forEach(threadName -> {
                        WorkerMetrics worker = metrics.get(threadName);

                        System.err.printf(
                                Locale.ROOT,
                                "  thread=%s leafTasks=%d firstFlights=%d time=%.3f ms%n",
                                threadName,
                                worker.leafTasks.sum(),
                                worker.firstFlights.sum(),
                                worker.elapsedNanos.sum() / 1_000_000.0
                        );
                    });
        }
        return result;
    }

    @Override
    public void close() {
        pool.shutdown();
    }

    private final class SearchTask extends RecursiveTask<Stage1SearchResult> {
        private final int from;
        private final int to;
        private final int begin;
        private final int end;
        private final ConcurrentHashMap<String, WorkerMetrics> metrics;

        private SearchTask(int from, int to, int begin, int end,  ConcurrentHashMap<String, WorkerMetrics> metrics) {
            this.from = from;
            this.to = to;
            this.begin = begin;
            this.end = end;
            this.metrics = metrics;
        }

        @Override
        protected Stage1SearchResult compute() {
            int size = end - begin;

            if (size <= threshold) {
                if (metrics == null) {
                    return kernel.searchRange(from, to, begin, end);
                }

                long startedNanos = System.nanoTime();
                Stage1SearchResult result = kernel.searchRange(from, to, begin, end);
                long elapsedNanos = System.nanoTime() - startedNanos;

                String threadName = Thread.currentThread().getName();
                WorkerMetrics workerMetrics = metrics.computeIfAbsent(threadName, ignored -> new WorkerMetrics());

                workerMetrics.leafTasks.increment();
                workerMetrics.firstFlights.add(size);
                workerMetrics.elapsedNanos.add(elapsedNanos);

                return result;
            }
            int middle = begin + ((end - begin) >>> 1);

            SearchTask leftTask = new SearchTask(from, to, begin, middle, metrics);
            SearchTask rightTask = new SearchTask(from, to, middle, end,  metrics);

            leftTask.fork();

            Stage1SearchResult rightResult = rightTask.compute();
            Stage1SearchResult leftResult = leftTask.join();

            return merge(leftResult, rightResult);
        }
    }

    private static Stage1SearchResult merge(
            Stage1SearchResult left,
            Stage1SearchResult right
    ) {
        Stage1TopRoutes topRoutes = new Stage1TopRoutes();

        topRoutes.offerAll(left.topRoutes());
        topRoutes.offerAll(right.topRoutes());

        return new Stage1SearchResult(left.count() + right.count(), topRoutes.sorted());
    }

    private static final class WorkerMetrics {
        private final LongAdder leafTasks = new LongAdder();
        private final LongAdder firstFlights = new LongAdder();
        private final LongAdder elapsedNanos = new LongAdder();
    }
}
