package com.miller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

public final class Stage1Main {

    private Stage1Main() {
    }

    public static void main(String[] args) throws Exception {
        Path scheduleFile = Path.of("data/schedule.bin");
        Path queriesFile = Path.of("data/queries.txt");
        String mode = "sequential";
        int availableProcessors = Runtime.getRuntime().availableProcessors();
        int threadCount = availableProcessors;
        int threshold = 4;

        int selectedQuery = 0;
        int warmupCount = 0;
        int runCount = 1;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--mode" -> mode = args[++i];
                case "--threads" -> threadCount = Integer.parseInt(args[++i]);
                case "--threshold" -> threshold = Integer.parseInt(args[++i]);
                case "--query" -> selectedQuery = Integer.parseInt(args[++i]);
                case "--warmup" -> warmupCount = Integer.parseInt(args[++i]);
                case "--runs" -> runCount = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }

        if (selectedQuery < 0) {
            throw new IllegalArgumentException("query must be non-negative");
        }
        if (warmupCount < 0) {
            throw new IllegalArgumentException("warmup must be non-negative");
        }
        if (runCount <= 0) {
            throw new IllegalArgumentException("runs must be positive");
        }
        if (selectedQuery != 0 || warmupCount > 0 || runCount > 1) {
            System.err.printf(
                    Locale.ROOT,
                    "benchmark mode=%s threads=%d threshold=%d "
                            + "P=%d warmup=%d runs=%d%n",
                    mode,
                    threadCount,
                    threshold,
                    availableProcessors,
                    warmupCount,
                    runCount
            );
        }

        Schedule schedule = Schedule.open(scheduleFile);
        ScheduleIndex index = new ScheduleIndex(schedule);
        Stage1Searcher search = Stage1SearcherFactory.create(mode, schedule, index, threadCount, threshold);
        try (search) {
            int queryNumber = 0;

            for (String line : Files.readAllLines(queriesFile)) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }

                String[] parts = line.split("\\s+");

                String from = parts[0];
                String to = parts[1];
                int day = Integer.parseInt(parts[2]);
                queryNumber++;
                if (selectedQuery != 0 && queryNumber != selectedQuery) {
                    continue;
                }

                for (int warmup = 0; warmup < warmupCount; warmup++) {
                    search.search(from, to, day);
                }

                long[] elapsedNanos = new long[runCount];
                Stage1SearchResult result = null;

                for (int run = 0; run < runCount; run++) {
                    long startedNanos = System.nanoTime();
                    result = search.search(from, to, day);
                    elapsedNanos[run] = System.nanoTime() - startedNanos;
                }
                Arrays.sort(elapsedNanos);

                int middle = runCount / 2;
                double medianNanos;

                if ((runCount & 1) == 1) {
                    medianNanos = elapsedNanos[middle];
                } else {
                    medianNanos = (elapsedNanos[middle - 1] + elapsedNanos[middle]) / 2.0;
                }

                double elapsedMillis = medianNanos / 1_000_000.0;

                System.out.printf(
                        Locale.ROOT,
                        "Q%d %s %s %d count=%d ms=%.3f%n",
                        queryNumber,
                        from,
                        to,
                        day,
                        result.count(),
                        elapsedMillis
                );

                for (Stage1Route route : result.topRoutes()) {
                    printRoute(route);
                }
            }
        }
    }

    private static void printRoute(Stage1Route route) {
        StringBuilder flightIds = new StringBuilder();

        for (int i = 0; i < route.flightCount(); i++) {
            if (i > 0) {
                flightIds.append('-');
            }
            flightIds.append(route.flightIdAt(i));
        }

        System.out.printf(
                "  %d %d %s%n",
                route.price(),
                route.durationMinutes(),
                flightIds
        );
    }
}
