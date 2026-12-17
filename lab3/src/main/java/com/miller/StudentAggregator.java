package com.miller;

import java.util.concurrent.CompletableFuture;

public class StudentAggregator implements Aggregator {
    private final BlockingAggregator delegate;

    public StudentAggregator(Kit kit) {
        delegate = new BlockingAggregator(kit);
    }

    @Override
    public CompletableFuture<Answer> search(Search search) {
        return delegate.search(search);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
