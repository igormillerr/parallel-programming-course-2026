package com.miller.tools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class BenchmarkResults {
    record Parsed(Map<String, Object> result, Map<String, Object> diagnostics,
                  Map<String, Object> dispatcher) {
    }

    private BenchmarkResults() {
    }

    static Parsed parse(String output) {
        Map<String, Object> result = null;
        Map<String, Object> diagnostics = null;
        Map<String, Object> dispatcher = null;
        String[] fields = {"rate", "n", "p50ms", "p99ms", "maxms", "late", "partial", "answered",
                "wrong", "orphans", "LIMIT", "requestsPerSearch", "threads", "rssMB"};

        for (String line : output.lines().toList()) {
            if (line.startsWith("stage2 diagnostics: ")) {
                diagnostics = BenchmarkJson.object(BenchmarkJson.parse(line.substring("stage2 diagnostics: ".length())));
            }
            if (line.startsWith("async dispatcher: ")) {
                dispatcher = new LinkedHashMap<>();
                for (String item : line.substring("async dispatcher: ".length()).split("\\s+")) {
                    String[] pair = item.split("=", 2);
                    dispatcher.put(pair[0], pair[1]);
                }
            }

            String[] parts = line.strip().split("\\s+");
            if (parts.length == 15 && List.of("HOLDS", "fails").contains(parts[14])) {
                if (result != null) {
                    throw new IllegalArgumentException("expected one harness result per process");
                }

                result = new LinkedHashMap<>();
                for (int i = 0; i < fields.length; i++) {
                    double value = Double.parseDouble(parts[i]);
                    if (!Double.isFinite(value)) {
                        throw new IllegalArgumentException("non-finite harness result");
                    }

                    result.put(fields[i], value);
                }

                result.put("verdict", parts[14]);
            }
        }

        if (result == null || diagnostics == null) {
            throw new IllegalArgumentException("missing harness row or diagnostics");
        }

        return new Parsed(result, diagnostics, dispatcher);
    }

    static double number(Map<String, Object> values, String name) {
        if (!(values.get(name) instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new IllegalArgumentException("missing or non-finite number: " + name);
        }

        return number.doubleValue();
    }

    static void validate(Map<String, Object> row, Map<String, Object> report, Map<String, Object> limits) {
        if (number(row, "n") <= 0) {
            throw new IllegalArgumentException("empty measurement");
        }

        requireZeros(row, List.of("wrong", "orphans", "LIMIT"));
        requireZeros(report, List.of("inFlightNow", "orphans", "limit", "badLines"));
        Map<String, Object> peaks = BenchmarkJson.object(report.get("maxInFlight"));
        if (!peaks.keySet().equals(limits.keySet())) {
            throw new IllegalArgumentException("airline set differs from configuration");
        }

        for (String airline : peaks.keySet()) {
            double peak = number(peaks, airline);
            if (peak < 0 || peak > number(limits, airline)) {
                throw new IllegalArgumentException("invalid in-flight peak for " + airline);
            }
        }
    }

    private static void requireZeros(Map<String, Object> values, List<String> keys) {
        for (String key : keys) {
            if (number(values, key) != 0) {
                throw new IllegalArgumentException("correctness/cleanup failure: " + key + "=" + values.get(key));
            }
        }
    }

    static void validateDiagnostics(Map<String, Object> diagnostics) {
        if (number(diagnostics, "elapsedMs") <= 0 || number(diagnostics, "capacity") <= 0
                || number(diagnostics, "peakBusy") < 0
                || number(diagnostics, "peakBusy") > number(diagnostics, "capacity")) {
            throw new IllegalArgumentException("invalid execution capacity/timing");
        }

        for (Object value : BenchmarkJson.object(diagnostics.get("timings")).values()) {
            Map<String, Object> timing = BenchmarkJson.object(value);
            for (String key : List.of("count", "totalMs", "meanMs", "maxMs")) {
                if (number(timing, key) < 0) {
                    throw new IllegalArgumentException("negative timing");
                }
            }

            double count = number(timing, "count");
            if (count <= 0 || number(timing, "meanMs") > number(timing, "maxMs") + 0.000002
                    || Math.abs(number(timing, "totalMs") / count - number(timing, "meanMs")) > 0.000002) {
                throw new IllegalArgumentException("inconsistent timing");
            }
        }
    }
}
