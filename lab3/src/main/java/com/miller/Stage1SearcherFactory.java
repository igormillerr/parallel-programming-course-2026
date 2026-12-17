package com.miller;

public final class Stage1SearcherFactory {

    private Stage1SearcherFactory() {
    }

    public static Stage1Searcher create(
            String mode,
            Schedule schedule,
            ScheduleIndex index,
            int threadCount,
            int threshold
    ) {
        return switch (mode) {
            case "sequential" -> new SequentialRouteSearch(schedule, index);
            case "static" -> new StaticParallelRouteSearch(schedule, index, threadCount);
            case "forkjoin" -> new ForkJoinRouteSearch(schedule, index, threadCount, threshold);
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        };
    }
}
