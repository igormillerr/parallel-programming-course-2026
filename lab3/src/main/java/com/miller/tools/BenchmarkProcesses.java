package com.miller.tools;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Owns only child processes started by this runner, including on Ctrl+C. */
final class BenchmarkProcesses implements AutoCloseable {
    private final Set<Process> children = ConcurrentHashMap.newKeySet();
    private final Thread shutdown = new Thread(this::stopChildren, "benchmark-shutdown");

    BenchmarkProcesses() {
        Runtime.getRuntime().addShutdownHook(shutdown);
    }

    synchronized Process start(List<String> command, Path root, Path log) throws IOException {
        Process process = new ProcessBuilder(command).directory(root.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        children.add(process);
        return process;
    }

    void run(List<String> command, Path root, Path log, Duration timeout) throws IOException, InterruptedException {
        Process process = start(command, root, log);
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException("process timed out; inspect " + log);
            }
            if (process.exitValue() != 0) {
                throw new IOException("process exited with " + process.exitValue() + "; inspect " + log);
            }
        }
        finally {
            stop(process);
            children.remove(process);
        }
    }

    private synchronized void stopChildren() {
        for (Process process : children) {
            stop(process);
        }

        children.clear();
    }

    private static void stop(Process process) {
        if (!process.isAlive()) {
            return;
        }

        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor();
            }
        }
        catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        stopChildren();
        Runtime.getRuntime().removeShutdownHook(shutdown);
    }
}
