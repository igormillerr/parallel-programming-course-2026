package com.miller;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class StaticParallelRouteSearch implements Stage1Searcher {
    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final boolean PRINT_METRICS = Boolean.getBoolean("stage1.metrics");

    private final Schedule schedule;
    private final ScheduleIndex index;
    private final SequentialRouteSearch kernel;
    private final int threadCount;
    private final ExecutorService pool;

    public StaticParallelRouteSearch(Schedule schedule, ScheduleIndex index, int threadCount) {
        if (threadCount <= 0) {
            throw new IllegalArgumentException("threadCount must be positive");
        }

        this.schedule = schedule;
        this.index = index;
        this.kernel = new SequentialRouteSearch(schedule, index);
        this.threadCount = threadCount;
        this.pool = Executors.newFixedThreadPool(threadCount);
    }

    @Override
    public Stage1SearchResult search(String fromCode, String toCode, int day) throws Exception {
        int from = schedule.airportId(fromCode);
        int to = schedule.airportId(toCode);

        if (from < 0 || to < 0) {
            throw new IllegalArgumentException("Unknown airport");
        }

        int dayStart = day * MINUTES_PER_DAY;
        int dayEnd = dayStart + MINUTES_PER_DAY;

        int firstFlightBegin = index.lowerBound(from, dayStart);
        int firstFlightEnd = index.lowerBound(from, dayEnd);
        int firstFlightCount = firstFlightEnd - firstFlightBegin;
        if (firstFlightCount == 0) {
            return new Stage1SearchResult(0, List.of());
        }

        int taskCount = Math.min(threadCount, firstFlightCount);
        int baseTaskSize = firstFlightCount / taskCount;
        int remainder = firstFlightCount % taskCount;

        List<Future<StaticTaskResult>> futures = new ArrayList<>(taskCount);
        int chunkBegin = firstFlightBegin;

        for (int task = 0; task < taskCount; task++) {
            int chunkSize = baseTaskSize + (task < remainder ? 1 : 0);
            int currentBegin = chunkBegin;
            int currentEnd = currentBegin + chunkSize;

            futures.add(pool.submit(() -> {
                String threadName = Thread.currentThread().getName();
                long startedNanos = System.nanoTime();

                Stage1SearchResult searchResult = kernel.searchRange(from, to, currentBegin, currentEnd);
                long elapsedNanos = System.nanoTime() - startedNanos;
                return new StaticTaskResult(
                        currentBegin,
                        currentEnd,
                        elapsedNanos,
                        threadName,
                        searchResult
                );
            }));
            chunkBegin = currentEnd;
        }

        long totalCount = 0;
        Stage1TopRoutes totalTop = new Stage1TopRoutes();

        if (PRINT_METRICS) {
            System.err.printf(
                    Locale.ROOT,
                    "static %s -> %s day=%d firstFlights=%d tasks=%d%n",
                    fromCode,
                    toCode,
                    day,
                    firstFlightCount,
                    taskCount
            );
        }

        for (Future<StaticTaskResult> future : futures) {
            StaticTaskResult taskResult = future.get();

            if (PRINT_METRICS) {
                System.err.printf(
                        Locale.ROOT,
                        "  thread=%s range=[%d,%d) firstFlights=%d time=%.3f ms%n",
                        taskResult.threadName(),
                        taskResult.begin() - firstFlightBegin,
                        taskResult.end() - firstFlightBegin,
                        taskResult.end() - taskResult.begin(),
                        taskResult.elapsedNanos() / 1_000_000.0
                );
            }

            Stage1SearchResult partial = taskResult.searchResult();

            totalCount += partial.count();
            totalTop.offerAll(partial.topRoutes());
        }

        return new Stage1SearchResult(totalCount, totalTop.sorted());
    }

    @Override
    public void close() {
        pool.shutdown();
    }

    private record StaticTaskResult(
            int begin,
            int end,
            long elapsedNanos,
            String threadName,
            Stage1SearchResult searchResult
    ) {
    }
}
