package com.miller.tools;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Sequential experiment runner; results remain compatible with scripts/plot-stage2.py. */
public final class Stage2BenchmarkMain {
    record Options(Path plan, Path output, int port, boolean externalMock, boolean resume) {
        static Options parse(String[] args) {
            Path plan = null;
            Path output = Path.of("build/stage2-runs");
            int port = 17700;
            boolean external = false;
            boolean resume = false;

            for (int i = 0; i < args.length; i++) {
                String option = args[i];
                if (option.equals("--external-mock")) {
                    external = true;
                }
                else if (option.equals("--resume")) {
                    resume = true;
                }
                else {
                    if (i + 1 == args.length) {
                        throw new IllegalArgumentException("missing value for " + option);
                    }

                    String value = args[++i];
                    switch (option) {
                        case "--plan" -> {
                            plan = Path.of(value);
                        }
                        case "--output" -> {
                            output = Path.of(value);
                        }
                        case "--port" -> {
                            port = Integer.parseInt(value);
                        }
                        default -> {
                            throw new IllegalArgumentException("unknown option " + option);
                        }
                    }
                }
            }

            if (plan == null || port < 1 || port > 65535) {
                throw new IllegalArgumentException("--plan is required; --port must be 1..65535");
            }

            return new Options(plan.toAbsolutePath(), output.toAbsolutePath(), port, external, resume);
        }
    }

    private final Path root = Path.of("").toAbsolutePath().normalize();
    private final Options options;
    private final BenchmarkProcesses processes;
    private final String classpath;
    private final String java;

    private Stage2BenchmarkMain(Options options, BenchmarkProcesses processes) {
        this.options = options;
        this.processes = processes;
        java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> entries = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            entries.add(Path.of(entry).toAbsolutePath().toString());
        }

        classpath = String.join(File.pathSeparator, entries);
    }

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        try (BenchmarkProcesses processes = new BenchmarkProcesses()) {
            new Stage2BenchmarkMain(options, processes).run();
        }
    }

    private void run() throws Exception {
        if (!Files.isDirectory(root.resolve("data")) || !Files.isDirectory(root.resolve("mock/src"))) {
            throw new IllegalArgumentException("run from the lab3 project root");
        }

        Map<String, Object> plan = read(options.plan());
        List<Map<String, Object>> cases = cases(plan);
        Files.createDirectories(options.output());
        Map<String, Object> hashes = fingerprints();
        saveEnvironment(hashes);
        Map<String, Object> limits = loadLimits();

        if (!options.externalMock()) {
            startMock();
        }
        if (BenchmarkResults.number(stats(), "inFlightNow") != 0) {
            throw new IllegalStateException("mock is busy");
        }

        Set<String> failedGroups = new HashSet<>();
        Set<String> sweepGroups = new HashSet<>();
        for (Map<String, Object> item : cases) {
            String group = item.get("phase") + ":" + label(item);
            boolean stopOnFail = Boolean.TRUE.equals(item.get("stopAfterFirstFail"));
            if (stopOnFail) {
                sweepGroups.add(group);
                if (failedGroups.contains(group)) {
                    continue;
                }
            }

            double seconds = duration(plan, item, "seconds", 20);
            double warmup = duration(plan, item, "warmup", 5);
            String name = name(item);
            Path recordPath = options.output().resolve(name + ".run.json");
            Map<String, Object> record;
            if (Files.exists(recordPath)) {
                record = read(recordPath);
                requireCompatible(record, item, hashes, seconds, warmup, options.resume());
                System.out.println("SKIP " + name);
            }
            else {
                System.out.println("RUN " + name);
                List<String> command = command(item, seconds, warmup);
                Path log = options.output().resolve(name + ".txt");
                processes.run(command, root, log, Duration.ofMillis((long) ((seconds + warmup + 60) * 1000)));
                BenchmarkResults.Parsed parsed = BenchmarkResults.parse(Files.readString(log));
                record = new LinkedHashMap<>();
                record.put("case", item);
                record.put("command", command);
                record.put("seconds", seconds);
                record.put("warmup", warmup);
                record.put("result", parsed.result());
                record.put("diagnostics", parsed.diagnostics());
                record.put("dispatcher", parsed.dispatcher());
                record.put("mock", stats());
                record.put("limits", limits);
                record.put("fingerprints", hashes);
                write(recordPath, record);
            }

            Map<String, Object> result = BenchmarkJson.object(record.get("result"));
            BenchmarkResults.validate(result, BenchmarkJson.object(record.get("mock")), limits);
            BenchmarkResults.validateDiagnostics(BenchmarkJson.object(record.get("diagnostics")));
            System.out.printf("  %s: p99=%s answered=%s threads=%s%n", result.get("verdict"),
                    result.get("p99ms"), result.get("answered"), result.get("threads"));
            if ("fails".equals(result.get("verdict"))) {
                failedGroups.add(group);
            }
        }

        sweepGroups.removeAll(failedGroups);
        if (!sweepGroups.isEmpty()) {
            throw new IllegalStateException("no fails found for " + sweepGroups + "; extend the rate grid");
        }
    }

    static void requireCompatible(Map<String, Object> record, Map<String, Object> item,
                                  Map<String, Object> hashes, double seconds, double warmup, boolean resume) {
        if (!resume || !Objects.equals(record.get("fingerprints"), hashes)
                || !Objects.equals(record.get("case"), item)
                || BenchmarkResults.number(record, "seconds") != seconds
                || BenchmarkResults.number(record, "warmup") != warmup) {
            throw new IllegalArgumentException("existing/incompatible result; use a new directory or --resume");
        }
    }

    static List<Map<String, Object>> cases(Map<String, Object> plan) {
        if (!(plan.get("runs") instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("plan must contain a nonempty runs array");
        }

        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Object value : list) {
            Map<String, Object> item = BenchmarkJson.object(value);
            if (!(item.get("phase") instanceof String phase) || !phase.matches("[a-zA-Z0-9_-]+")
                    || !List.of("async", "blocking").contains(item.get("model"))) {
                throw new IllegalArgumentException("invalid phase/model");
            }
            if (BenchmarkResults.number(item, "rate") <= 0 || duration(plan, item, "seconds", 20) <= 0
                    || duration(plan, item, "warmup", 5) < 0) {
                throw new IllegalArgumentException("invalid rate/duration");
            }
            if (item.containsKey("stopAfterFirstFail") && !(item.get("stopAfterFirstFail") instanceof Boolean)) {
                throw new IllegalArgumentException("stopAfterFirstFail must be boolean");
            }

            positiveInteger(item.getOrDefault("repeat", 1));
            if (item.get("model").equals("blocking")) {
                positiveInteger(item.get("pool"));
            }
            if (!names.add(name(item))) {
                throw new IllegalArgumentException("duplicate experiment case: " + name(item));
            }

            result.add(item);
        }

        return result;
    }

    private static int positiveInteger(Object value) {
        if (!(value instanceof Number number) || number.doubleValue() < 1
                || number.doubleValue() != number.intValue()) {
            throw new IllegalArgumentException("expected positive integer");
        }

        return number.intValue();
    }

    private static double duration(Map<String, Object> plan, Map<String, Object> item, String key, int fallback) {
        return BenchmarkResults.number(Map.of(key, item.getOrDefault(key, plan.getOrDefault(key, fallback))), key);
    }

    private static String numeric(Object value) {
        return new java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
    }

    private static String label(Map<String, Object> item) {
        return item.get("model").equals("async") ? "async" : "blocking-" + numeric(item.get("pool"));
    }

    private static String name(Map<String, Object> item) {
        return item.get("phase") + "-" + label(item) + "-" + numeric(item.get("rate"))
                + "-r" + positiveInteger(item.getOrDefault("repeat", 1));
    }

    private List<String> command(Map<String, Object> item, double seconds, double warmup) {
        String impl = item.get("model").equals("async") ? "AsyncAggregator" : "BlockingAggregator";
        List<String> command = new ArrayList<>(List.of(java, "-Xmx2g", "-cp", classpath,
                "com.miller.Harness", "--data", "data", "--impl", "com.miller." + impl,
                "--port", Integer.toString(options.port()), "--rate", numeric(item.get("rate")),
                "--seconds", numeric(seconds), "--warmup", numeric(warmup), "--connections", "8",
                "--opt", "finishReserveMs=10", "--opt", "retries=2", "--opt", "retryMinMs=20",
                "--opt", "diagnostics=1"));
        if (item.get("model").equals("blocking")) {
            command.addAll(List.of("--opt", "pool=" + numeric(item.get("pool"))));
        }

        return command;
    }

    private Map<String, Object> fingerprints() throws Exception {
        List<Path> paths = new ArrayList<>();
        for (String directory : List.of("src/main/java", "mock/src")) {
            try (var files = Files.walk(root.resolve(directory))) {
                paths.addAll(files.filter(path -> path.toString().endsWith(".java")).sorted().toList());
            }
        }
        for (String name : List.of("schedule.bin", "searches.txt", "airlines.conf")) {
            paths.add(root.resolve("data").resolve(name));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        for (Path path : paths) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path);
                 var output = new DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
                input.transferTo(output);
            }

            result.put(root.relativize(path).toString().replace(File.separatorChar, '/'),
                    HexFormat.of().formatHex(digest.digest()));
        }

        return result;
    }

    private Map<String, Object> loadLimits() throws IOException {
        Map<String, Object> limits = new LinkedHashMap<>();
        for (String line : Files.readAllLines(root.resolve("data/airlines.conf"))) {
            if (line.isBlank() || line.strip().startsWith("#")) {
                continue;
            }

            String[] parts = line.strip().split("\\s+");
            int limit = Integer.parseInt(parts[1]);
            positiveInteger(limit);
            if (limits.putIfAbsent(parts[0], limit) != null) {
                throw new IllegalArgumentException("duplicate airline " + parts[0]);
            }
        }

        return limits;
    }

    private void saveEnvironment(Map<String, Object> hashes) throws Exception {
        Path target = options.output().resolve("environment.json");
        if (Files.exists(target) && !Objects.equals(read(target).get("fingerprints"), hashes)) {
            throw new IllegalArgumentException("source/data changed; use a new output directory");
        }

        Map<String, Object> environment = new LinkedHashMap<>();
        environment.put("platform", System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " " + System.getProperty("os.arch"));
        environment.put("cpuCount", Runtime.getRuntime().availableProcessors());
        environment.put("java", optionalCommand(List.of(java, "-version")));
        environment.put("lscpu", optionalCommand(List.of("lscpu")));
        environment.put("macCpu", optionalCommand(List.of("sysctl", "-n", "machdep.cpu.brand_string")));
        environment.put("fingerprints", hashes);
        for (String name : List.of("cpu.max", "memory.max", "pids.max")) {
            Path path = Path.of("/sys/fs/cgroup", name);
            environment.put(name, Files.isReadable(path) ? Files.readString(path).strip() : null);
        }

        write(target, environment);
    }

    private String optionalCommand(List<String> command) throws IOException, InterruptedException {
        Path log = Files.createTempFile(options.output(), "environment-", ".txt");
        try {
            processes.run(command, root, log, Duration.ofSeconds(5));
            return Files.readString(log).strip();
        }
        catch (IOException unavailable) {
            return null;
        }
        finally {
            Files.deleteIfExists(log);
        }
    }

    private void startMock() throws Exception {
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress("127.0.0.1", options.port()));
        }

        Path classes = root.resolve("build/stage2-mock");
        Files.createDirectories(classes);
        List<String> compile = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(),
                "--release", "21", "-cp", classpath, "-d", classes.toString()));
        try (var files = Files.walk(root.resolve("mock/src"))) {
            compile.addAll(files.filter(path -> path.toString().endsWith(".java")).sorted().map(Path::toString).toList());
        }

        processes.run(compile, root, options.output().resolve("mock-build.log"), Duration.ofSeconds(60));
        Process mock = processes.start(List.of(java, "-Xmx3g", "-cp", classes + File.pathSeparator + classpath,
                "lab3mock.Mock", "--schedule", "data/schedule.bin", "--airlines", "data/airlines.conf",
                "--port", Integer.toString(options.port())), root, options.output().resolve("mock.log"));
        for (int attempt = 0; attempt < 100; attempt++) {
            if (!mock.isAlive()) {
                throw new IOException("mock exited; inspect mock.log");
            }

            try {
                stats();
                return;
            }
            catch (IOException notReady) {
                Thread.sleep(100);
            }
        }

        throw new IOException("mock did not start");
    }

    private Map<String, Object> stats() throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", options.port()), 3000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("STATS\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String response = reader.readLine();
            if (response == null) {
                throw new IOException("mock closed the control connection");
            }

            return BenchmarkJson.object(BenchmarkJson.parse(response));
        }
    }

    private static Map<String, Object> read(Path path) throws IOException {
        return BenchmarkJson.object(BenchmarkJson.parse(Files.readString(path)));
    }

    private static void write(Path path, Object value) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), "benchmark-", ".tmp");
        try {
            Files.writeString(temporary, BenchmarkJson.write(value) + "\n");
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        }
        finally {
            Files.deleteIfExists(temporary);
        }
    }
}
