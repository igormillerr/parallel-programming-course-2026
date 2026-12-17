package com.miller;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

final class Stage2Diagnostics {
    private final boolean enabled;
    private final long startedAt = System.nanoTime();
    private final Map<String, Timing> timings = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final AtomicInteger busy = new AtomicInteger();
    private final LongAccumulator peakBusy = new LongAccumulator(Long::max, 0);

    Stage2Diagnostics(boolean enabled) {
        this.enabled = enabled;
    }

    void increment(String name) {
        if (enabled) {
            counters.computeIfAbsent(name, ignored -> new LongAdder()).increment();
        }
    }

    void duration(String name, long nanos) {
        if (enabled) {
            timings.computeIfAbsent(name, ignored -> new Timing()).add(Math.max(0, nanos));
        }
    }

    void airlineWait(String airline, long nanos) {
        duration("permitWait", nanos);
        duration("permitWait." + airline, nanos);
    }

    void attempt(String airline, long nanos) {
        duration("attempt", nanos);
        duration("attempt." + airline, nanos);
    }

    void workerStarted() {
        if (enabled) {
            peakBusy.accumulate(busy.incrementAndGet());
        }
    }

    void workerFinished(long nanos) {
        if (enabled) {
            duration("workerBusy", nanos);
            busy.decrementAndGet();
        }
    }

    void print(String model, int capacity) {
        if (!enabled) {
            return;
        }

        StringBuilder json = new StringBuilder();
        json.append("stage2 diagnostics: {\"model\":\"").append(model)
                .append("\",\"capacity\":").append(capacity)
                .append(",\"elapsedMs\":").append(number((System.nanoTime() - startedAt) / 1e6))
                .append(",\"peakBusy\":").append(peakBusy.get()).append(",\"counters\":{");
        boolean comma = false;

        for (var entry : new TreeMap<>(counters).entrySet()) {
            if (comma) {
                json.append(',');
            }

            json.append('"').append(entry.getKey()).append("\":").append(entry.getValue().sum());
            comma = true;
        }

        json.append("},\"timings\":{");
        comma = false;

        for (var entry : new TreeMap<>(timings).entrySet()) {
            if (comma) {
                json.append(',');
            }

            Timing timing = entry.getValue();
            long count = timing.count.sum();
            double totalMs = timing.total.sum() / 1e6;
            json.append('"').append(entry.getKey()).append("\":{\"count\":").append(count)
                    .append(",\"totalMs\":").append(number(totalMs))
                    .append(",\"meanMs\":").append(number(count == 0 ? 0 : totalMs / count))
                    .append(",\"maxMs\":").append(number(timing.max.get() / 1e6)).append('}');
            comma = true;
        }

        System.out.println(json.append("}}").toString());
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.6f", value);
    }

    private static final class Timing {
        private final LongAdder count = new LongAdder();
        private final LongAdder total = new LongAdder();
        private final LongAccumulator max = new LongAccumulator(Long::max, 0);

        private void add(long nanos) {
            count.increment();
            total.add(nanos);
            max.accumulate(nanos);
        }
    }
}
