package com.miller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class Stage1BenchmarkMain {
    private static final Set<Integer> SELECTED_QUERIES = Set.of(1, 2, 6, 11);
    private static final int WARMUP_COUNT = 3;
    private static final int RUN_COUNT = 5;
    private static final int FORK_JOIN_THRESHOLD = 2;

    private Stage1BenchmarkMain() {
    }

    public static void main(String[] args) throws Exception {
        List<BenchmarkQuery> queries = readSelectedQueries(Path.of("data/queries.txt"));
        Schedule schedule = Schedule.open(Path.of("data/schedule.bin"));
        ScheduleIndex index = new ScheduleIndex(schedule);
        int processorCount = Runtime.getRuntime().availableProcessors();
        int[] threadCounts = createThreadCounts(processorCount);
        System.out.println("query,mode,threads,threshold,median_ms,count");

        runConfiguration("sequential", 1, 0, queries, schedule, index);

        for (int threadCount : threadCounts) {
            runConfiguration("static", threadCount, 0, queries, schedule, index);
        }

        for (int threadCount : threadCounts) {
            runConfiguration("forkjoin", threadCount, FORK_JOIN_THRESHOLD, queries, schedule, index);
        }
    }

    private static List<BenchmarkQuery> readSelectedQueries(Path queriesFile) throws Exception {
        List<BenchmarkQuery> result = new ArrayList<>();
        int queryNumber = 0;

        for (String line : Files.readAllLines(queriesFile)) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            queryNumber++;

            if (!SELECTED_QUERIES.contains(queryNumber)) {
                continue;
            }
            String[] parts = line.split("\\s+");

            result.add(new BenchmarkQuery(
                    queryNumber,
                    parts[0],
                    parts[1],
                    Integer.parseInt(parts[2])
            ));
        }

        if (result.size() != SELECTED_QUERIES.size()) {
            throw new IllegalStateException("Not all benchmark queries were found"
            );
        }

        return List.copyOf(result);
    }

    private record BenchmarkQuery(
            int number,
            String from,
            String to,
            int day
    ) {
    }

    private static int[] createThreadCounts(int processorCount) {
        List<Integer> counts = new ArrayList<>();
        for (int threads = 1; threads < processorCount; threads *= 2) {
            counts.add(threads);
        }

        counts.add(processorCount);
        counts.add(processorCount * 2);
        return counts.stream()
                .mapToInt(Integer::intValue)
                .toArray();
    }

    private static void runConfiguration(
            String mode,
            int threadCount,
            int threshold,
            List<BenchmarkQuery> queries,
            Schedule schedule,
            ScheduleIndex index
    ) throws Exception {
        try (Stage1Searcher search = Stage1SearcherFactory.create(mode, schedule, index, threadCount, threshold)) {
            for (BenchmarkQuery query : queries) {
                BenchmarkMeasurement measurement = measure(search, query);

                System.out.printf(
                        Locale.ROOT,
                        "Q%d,%s,%d,%d,%.3f,%d%n",
                        query.number(),
                        mode,
                        threadCount,
                        threshold,
                        measurement.medianMillis(),
                        measurement.count()
                );

                System.out.flush();
            }
        }
    }

    private static BenchmarkMeasurement measure(Stage1Searcher search, BenchmarkQuery query) throws Exception {
        for (int warmup = 0; warmup < WARMUP_COUNT; warmup++) {
            search.search(query.from(), query.to(), query.day());
        }
        long[] elapsedNanos = new long[RUN_COUNT];
        Stage1SearchResult result = null;

        for (int run = 0; run < RUN_COUNT; run++) {
            long startedNanos = System.nanoTime();
            result = search.search(query.from(), query.to(), query.day());
            elapsedNanos[run] = System.nanoTime() - startedNanos;
        }

        Arrays.sort(elapsedNanos);
        double medianMillis = elapsedNanos[RUN_COUNT / 2] / 1_000_000.0;

        return new BenchmarkMeasurement(medianMillis, result.count());
    }

    private record BenchmarkMeasurement(
            double medianMillis,
            long count
    ) {
    }
}
