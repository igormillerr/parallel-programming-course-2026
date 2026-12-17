package com.miller;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Stage2SearchPlan {

    public record FlightRef(PriceKey key, int flightId) {
    }

    public record Dependency(Set<Integer> flightIds, Set<Integer> routeIndices) {
        public Dependency {
            flightIds = Collections.unmodifiableSet(new LinkedHashSet<>(flightIds));
            routeIndices = Collections.unmodifiableSet(new LinkedHashSet<>(routeIndices));
        }
    }

    private final Search search;
    private final List<List<FlightRef>> routes;
    private final Map<PriceKey, Dependency> dependencies;

    public Stage2SearchPlan(Search source) {
        search = new Search(source.id(), source.from(), source.to(), source.day(),
                source.routes().stream().map(r -> new Search.Route(List.copyOf(r.flights()))).toList(),
                source.deadlineNanos());

        List<List<FlightRef>> routeRefs = new ArrayList<>();
        Map<PriceKey, Set<Integer>> flights = new LinkedHashMap<>();
        Map<PriceKey, Set<Integer>> indices = new LinkedHashMap<>();

        for (int i = 0; i < search.routes().size(); i++) {
            List<FlightRef> refs = new ArrayList<>();

            for (Flight flight : search.routes().get(i).flights()) {
                PriceKey key = flight.priceKey();
                refs.add(new FlightRef(key, flight.id()));

                flights.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(flight.id());
                indices.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(i);
            }

            routeRefs.add(List.copyOf(refs));
        }

        routes = List.copyOf(routeRefs);

        Map<PriceKey, Dependency> deps = new LinkedHashMap<>();
        flights.forEach((key, ids) -> {
            deps.put(key, new Dependency(ids, indices.get(key)));
        });

        dependencies = Collections.unmodifiableMap(deps);
    }

    public Search getSearch() {
        return search;
    }

    public List<List<FlightRef>> getRoutes() {
        return routes;
    }

    public Map<PriceKey, Dependency> getDependencies() {
        return dependencies;
    }

    public Answer answer(Map<PriceKey, PriceResult> replies) {
        List<Answer.RouteResult> results = new ArrayList<>(routes.size());

        for (List<FlightRef> route : routes) {
            boolean unknown = false;
            boolean noSeats = false;
            int total = 0;

            for (FlightRef flight : route) {
                PriceResult reply = replies.get(flight.key());
                if (reply == null || !reply.ok()) {
                    unknown = true;
                    continue;
                }

                int price = reply.priceOf(flight.flightId());
                if (price < 0) {
                    noSeats = true;
                }
                else {
                    total += price;
                }
            }

            results.add(noSeats ? Answer.RouteResult.NO_SEATS
                    : unknown ? Answer.RouteResult.UNPRICED : Answer.RouteResult.priced(total));
        }

        return Answer.of(search, results);
    }
}
