package com.miller.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Standalone checks for experiment tooling; does not execute aggregator tests. */
public final class Stage2BenchmarkChecks {
    private static final String ROW = String.join(" ", "25", "500", "250.0", "291.4", "292.0",
            "0.00", "24.00", "99.12", "0", "0", "0", "37.2", "210", "500", "HOLDS");
    private static final String LOG = "Picked up JAVA_TOOL_OPTIONS: example\n"
            + "stage2 diagnostics: {\"capacity\": 200}\n"
            + "rate n p50ms p99ms maxms late% partial% answered% wrong orphans LIMIT req/srch threads rssMB\n"
            + ROW + "\n";
    private static int assertions;

    private Stage2BenchmarkChecks() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            System.out.println(ProcessHandle.current().pid());
            System.out.flush();
            Thread.sleep(Duration.ofMinutes(1));
            return;
        }

        parseWithCompleteOutput();
        parseWithIncompleteOutput();
        validateWithCorrectnessFailures();
        validateWithInvalidAirlinePeaks();
        validateDiagnosticsWithInconsistentTiming();
        parseWithJsonValues();
        casesWithInvalidPlans();
        requireCompatibleWithChangedInputs();
        runWithTimeoutAndClose();
        System.out.println("Stage2 benchmark checks passed: " + assertions + " assertions");
    }

    private static void parseWithCompleteOutput() {
        BenchmarkResults.Parsed parsed = BenchmarkResults.parse(LOG);
        check(BenchmarkResults.number(parsed.result(), "rate") == 25, "rate");
        check(BenchmarkResults.number(parsed.result(), "answered") == 99.12, "answered");
        check(parsed.result().get("verdict").equals("HOLDS"), "verdict");
        check(BenchmarkResults.number(parsed.diagnostics(), "capacity") == 200, "capacity");
        check(parsed.dispatcher() == null, "blocking dispatcher");

        parsed = BenchmarkResults.parse(LOG + "async dispatcher: tasks=10 meanQueueMs=0.1 maxQueueMs=0.2\n");
        check(parsed.dispatcher().get("tasks").equals("10"), "async dispatcher");
    }

    private static void parseWithIncompleteOutput() {
        for (String invalid : List.of("impl com.miller.AsyncAggregator\n", ROW, LOG + ROW,
                LOG.replace("stage2 diagnostics:", "missing:"))) {
            rejects(() -> {
                BenchmarkResults.parse(invalid);
            });
        }
    }

    private static Map<String, Object> row() {
        return new LinkedHashMap<>(Map.of("n", 500, "wrong", 0, "orphans", 0, "LIMIT", 0, "verdict", "fails"));
    }

    private static Map<String, Object> report() {
        return new LinkedHashMap<>(Map.of("inFlightNow", 0, "orphans", 0, "limit", 0,
                "badLines", 0, "maxInFlight", Map.of("AA", 2)));
    }

    private static void validateWithCorrectnessFailures() {
        Map<String, Object> limits = Map.of("AA", 2);
        BenchmarkResults.validate(row(), report(), limits);
        assertions++;

        for (String field : List.of("wrong", "orphans", "LIMIT", "n")) {
            Map<String, Object> invalid = row();
            invalid.put(field, field.equals("n") ? 0 : 1);
            rejects(() -> {
                BenchmarkResults.validate(invalid, report(), limits);
            });
        }

        for (String field : List.of("inFlightNow", "orphans", "limit", "badLines")) {
            Map<String, Object> invalid = report();
            invalid.put(field, 1);
            rejects(() -> {
                BenchmarkResults.validate(row(), invalid, limits);
            });
        }
    }

    private static void validateWithInvalidAirlinePeaks() {
        for (Map<String, Object> peaks : List.<Map<String, Object>>of(Map.of("AA", 3), Map.of("AA", -1),
                Map.of("AA", 2, "BB", 1), Map.of())) {
            Map<String, Object> invalid = report();
            invalid.put("maxInFlight", peaks);
            rejects(() -> {
                BenchmarkResults.validate(row(), invalid, Map.of("AA", 2));
            });
        }
    }

    private static void validateDiagnosticsWithInconsistentTiming() {
        Map<String, Object> timing = new LinkedHashMap<>(Map.of("count", 2, "totalMs", 10, "meanMs", 5, "maxMs", 8));
        Map<String, Object> diagnostics = new LinkedHashMap<>(Map.of("elapsedMs", 100, "capacity", 2,
                "peakBusy", 2, "timings", Map.of("attempt", timing)));
        BenchmarkResults.validateDiagnostics(diagnostics);
        assertions++;

        diagnostics.put("peakBusy", 3);
        rejects(() -> {
            BenchmarkResults.validateDiagnostics(diagnostics);
        });

        diagnostics.put("peakBusy", 2);
        for (String field : List.of("count", "totalMs", "meanMs", "maxMs")) {
            Object previous = timing.put(field, 0);
            rejects(() -> {
                BenchmarkResults.validateDiagnostics(diagnostics);
            });
            timing.put(field, previous);
        }
    }

    private static void parseWithJsonValues() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("text", "quote: \" slash: \\ newline: \n tab: \t unicode: А control: \b\f");
        List<Object> array = new ArrayList<>(List.of(true, false, Map.of(), List.of(), 0, -12.5, 125, 0.001));
        array.add(null);
        values.put("array", array);
        String encoded = BenchmarkJson.write(values);
        Object decoded = BenchmarkJson.parse(encoded);
        check(BenchmarkJson.object(decoded).get("text").equals(values.get("text")), "string escaping");
        check(BenchmarkJson.parse(BenchmarkJson.write(decoded)).equals(decoded), "JSON round trip");
        check(BenchmarkJson.parse("1.25e+2").equals(BenchmarkJson.parse("125.0")), "numeric normalization");
        check(BenchmarkJson.write(BenchmarkJson.parse("200")).equals("200"), "integer preserved for plotter");
        check(BenchmarkJson.parse("\"\\u0410\"").equals("А"), "unicode escape");

        for (String invalid : List.of("", "01", "1.", "+1", "NaN", "[1,]", "{\"a\":1,}",
                "{\"a\":null,\"a\":2}", "true false", "\"\\x\"", "\"unterminated", "\"\n\"")) {
            rejects(() -> {
                BenchmarkJson.parse(invalid);
            });
        }
    }

    private static void casesWithInvalidPlans() throws Exception {
        Map<String, Object> original = BenchmarkJson.object(BenchmarkJson.parse(
                Files.readString(Path.of("results/stage2/stage2-experiment-plan.json"))));
        check(Stage2BenchmarkMain.cases(original).size() == 42, "full experiment plan");

        Map<String, Object> item = new LinkedHashMap<>(Map.of("phase", "smoke", "model", "blocking", "pool", 200, "rate", 25));
        Map<String, Object> plan = Map.of("runs", List.of(item));
        check(Stage2BenchmarkMain.cases(plan).size() == 1, "valid plan");
        for (var entry : Map.of("phase", "../escape", "model", "unknown", "rate", 0,
                "pool", 1.5, "warmup", -1, "seconds", 0, "repeat", 0, "stopAfterFirstFail", "true").entrySet()) {
            Object previous = item.put(entry.getKey(), entry.getValue());
            rejects(() -> {
                Stage2BenchmarkMain.cases(plan);
            });
            item.remove(entry.getKey());
            if (previous != null) {
                item.put(entry.getKey(), previous);
            }
        }

        rejects(() -> {
            Stage2BenchmarkMain.cases(Map.of("runs", List.of(item, item)));
        });
    }

    private static void requireCompatibleWithChangedInputs() {
        Map<String, Object> item = BenchmarkJson.object(BenchmarkJson.parse("{\"rate\":25.0}"));
        Map<String, Object> hashes = Map.of("source", "sha256");
        Map<String, Object> record = BenchmarkJson.object(BenchmarkJson.parse(BenchmarkJson.write(
                Map.of("case", item, "fingerprints", hashes, "seconds", 20, "warmup", 5))));
        Stage2BenchmarkMain.requireCompatible(record, item, hashes, 20, 5, true);
        assertions++;

        rejects(() -> {
            Stage2BenchmarkMain.requireCompatible(record, item, hashes, 20, 5, false);
        });
        rejects(() -> {
            Stage2BenchmarkMain.requireCompatible(record, item, Map.of("source", "changed"), 20, 5, true);
        });
        rejects(() -> {
            Stage2BenchmarkMain.requireCompatible(record, Map.of("rate", 26), hashes, 20, 5, true);
        });
        rejects(() -> {
            Stage2BenchmarkMain.requireCompatible(record, item, hashes, 21, 5, true);
        });
        rejects(() -> {
            Stage2BenchmarkMain.requireCompatible(record, item, hashes, 20, 6, true);
        });
    }

    private static void runWithTimeoutAndClose() throws Exception {
        Path log = Files.createTempFile("benchmark-process-check-", ".log");
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Stage2BenchmarkChecks.class.getName(), "child");
        Process child;
        try (BenchmarkProcesses processes = new BenchmarkProcesses()) {
            try {
                processes.run(command, Path.of("."), log, Duration.ofSeconds(2));
                throw new AssertionError("timeout was ignored");
            }
            catch (IOException expected) {
                check(expected.getMessage().contains("timed out"), "process timeout");
            }

            long pid = Long.parseLong(Files.readAllLines(log).getLast());
            check(ProcessHandle.of(pid).isEmpty(), "timed-out process reaped");
            child = processes.start(command, Path.of("."), log);
        }
        finally {
            Files.deleteIfExists(log);
        }

        check(!child.isAlive(), "owned process stopped on close");
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        }
        catch (IllegalArgumentException expected) {
            assertions++;
            return;
        }

        throw new AssertionError("invalid input accepted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }

        assertions++;
    }
}
