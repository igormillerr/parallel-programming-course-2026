package com.miller;

import java.nio.file.Files;
import java.nio.file.Path;

public final class Stage1Main {

    private Stage1Main() {
    }

    public static void main(String[] args) throws Exception {
        Path scheduleFile = args.length >= 1
                ? Path.of(args[0])
                : Path.of("data/schedule.bin");

        Path queriesFile = args.length >= 2
                ? Path.of(args[1])
                : Path.of("data/queries.txt");

        Schedule schedule = Schedule.open(scheduleFile);
        ScheduleIndex index = new ScheduleIndex(schedule);
        SequentialRouteSearch search = new SequentialRouteSearch(schedule, index);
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

            long startedNanos = System.nanoTime();

            Stage1SearchResult result = search.search(from, to, day);

            long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000;

            System.out.printf(
                    "Q%d %s %s %d count=%d ms=%d%n",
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
