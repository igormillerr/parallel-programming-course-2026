package com.miller;

import java.util.List;

public record Stage1SearchResult(
        long count,
        List<Stage1Route> topRoutes
) {
    public Stage1SearchResult {
        topRoutes = List.copyOf(topRoutes);
    }
}
