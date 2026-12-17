package com.miller;

public interface Stage1Searcher extends AutoCloseable {

    Stage1SearchResult search(
            String fromCode,
            String toCode,
            int day
    ) throws Exception;

    @Override
    default void close() throws Exception {
    }
}
