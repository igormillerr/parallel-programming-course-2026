package com.miller;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class Stage2SearchContext {
    public enum State {
        RUNNING,
        FINISHING,
        FINISHED
    }

    private final Object lock = new Object();
    private final Stage2SearchPlan plan;
    private final long stopNanos;
    private final CompletableFuture<Answer> result = new CompletableFuture<>();
    private final Map<PriceKey, PriceResult> replies = new HashMap<>();
    private final Map<PriceKey, Request> active = new HashMap<>();
    private final Set<PriceKey> completed = new HashSet<>();
    private State state = State.RUNNING;
    private boolean cancellationDispatched;
    private Throwable failure;

    public Stage2SearchContext(Search search, Duration finishReserve) {
        if (finishReserve.isNegative()) {
            throw new IllegalArgumentException("negative finish reserve");
        }

        plan = new Stage2SearchPlan(search);
        stopNanos = search.deadlineNanos() - finishReserve.toNanos();
    }

    public Stage2SearchPlan getPlan() {
        return plan;
    }

    public long getStopNanos() {
        return stopNanos;
    }

    public long getRemainingNanos() {
        return Math.max(0, stopNanos - System.nanoTime());
    }

    public CompletableFuture<Answer> getFuture() {
        return result.copy();
    }

    public State getState() {
        synchronized (lock) {
            return state;
        }
    }

    public boolean allRequestsCompleted() {
        synchronized (lock) {
            return completed.size() == plan.getDependencies().size();
        }
    }

    public Request register(PriceKey key, Consumer<Request> cancel) {
        Objects.requireNonNull(cancel);

        synchronized (lock) {
            if (!plan.getDependencies().containsKey(key)) {
                throw new IllegalArgumentException("foreign key " + key);
            }
            if (state != State.RUNNING || getRemainingNanos() == 0) {
                return null;
            }
            if (active.containsKey(key) || completed.contains(key)) {
                throw new IllegalStateException("key already registered " + key);
            }

            Request request = new Request(key, cancel);
            active.put(key, request);

            return request;
        }
    }

    public void finish() {
        List<Request> stopping;

        synchronized (lock) {
            if (state != State.RUNNING) {
                return;
            }

            state = State.FINISHING;
            stopping = List.copyOf(active.values());
        }

        for (Request request : stopping) {
            try {
                request.cancel.accept(request);
            }
            catch (RuntimeException error) {
                synchronized (lock) {
                    rememberFailure(error);
                }
            }
        }

        synchronized (lock) {
            cancellationDispatched = true;
        }

        publishIfClean();
    }

    private void rememberFailure(Throwable error) {
        if (failure == null) {
            failure = error;
        }
        else if (failure != error) {
            failure.addSuppressed(error);
        }
    }

    private void publishIfClean() {
        Map<PriceKey, PriceResult> snapshot;
        Throwable error;

        synchronized (lock) {
            if (state != State.FINISHING || !cancellationDispatched || !active.isEmpty()) {
                return;
            }

            snapshot = Map.copyOf(replies);
            error = failure;
            state = State.FINISHED;
        }

        if (error != null) {
            result.completeExceptionally(error);
        }
        else {
            try {
                result.complete(plan.answer(snapshot));
            }
            catch (RuntimeException invalidAnswer) {
                result.completeExceptionally(invalidAnswer);
            }
        }
    }

    public final class Request {
        private final PriceKey key;
        private final Consumer<Request> cancel;
        private boolean done;

        private Request(PriceKey key, Consumer<Request> cancel) {
            this.key = key;
            this.cancel = cancel;
        }

        public PriceKey getKey() {
            return key;
        }

        public boolean tryRun(Runnable action) {
            Objects.requireNonNull(action);

            synchronized (lock) {
                if (done || state != State.RUNNING || getRemainingNanos() == 0) {
                    return false;
                }

                action.run();

                return true;
            }
        }

        public void complete(PriceResult reply) {
            Objects.requireNonNull(reply);

            acknowledge(reply, null);
        }

        public void fail(Throwable error) {
            acknowledge(null, Objects.requireNonNull(error));
        }

        private void acknowledge(PriceResult reply, Throwable error) {
            synchronized (lock) {
                if (done) {
                    return;
                }
                done = true;

                if (reply != null && reply.ok()) {
                    replies.put(key, reply);
                }
                if (error != null) {
                    rememberFailure(error);
                }

                active.remove(key);
                completed.add(key);
            }

            publishIfClean();
        }
    }
}
