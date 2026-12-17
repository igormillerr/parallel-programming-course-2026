package com.miller;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class Stage1TopRoutes {
    private static final int LIMIT = 10;

    private final Stage1Route[] routes = new Stage1Route[LIMIT];

    private int size;
    private int worstIndex = -1;

    public void offer(
            int price,
            int durationMinutes,
            int flightCount,
            int firstFlightId,
            int secondFlightId,
            int thirdFlightId
    ) {
        if (size < LIMIT) {
            routes[size] = new Stage1Route(
                    price,
                    durationMinutes,
                    flightCount,
                    firstFlightId,
                    secondFlightId,
                    thirdFlightId
            );
            size++;
            recomputeWorstIndex();
            return;
        }

        Stage1Route worst = routes[worstIndex];
        if (compareCandidate(
                price,
                durationMinutes,
                flightCount,
                firstFlightId,
                secondFlightId,
                thirdFlightId,
                worst
        ) < 0) {
            routes[worstIndex] = new Stage1Route(
                    price,
                    durationMinutes,
                    flightCount,
                    firstFlightId,
                    secondFlightId,
                    thirdFlightId
            );
            recomputeWorstIndex();
        }
    }

    public List<Stage1Route> sorted() {
        List<Stage1Route> result = new ArrayList<>(size);
        result.addAll(Arrays.asList(routes).subList(0, size));
        result.sort(null);
        return List.copyOf(result);
    }

    public void offer(Stage1Route route) {
        if (size < LIMIT) {
            routes[size] = route;
            size++;
            recomputeWorstIndex();
            return;
        }

        if (route.compareTo(routes[worstIndex]) < 0) {
            routes[worstIndex] = route;
            recomputeWorstIndex();
        }
    }

    public void offerAll(List<Stage1Route> candidates) {
        for (Stage1Route route : candidates) {
            offer(route);
        }
    }

    private void recomputeWorstIndex() {
        worstIndex = 0;

        for (int i = 1; i < size; i++) {
            if (routes[i].compareTo(routes[worstIndex]) > 0) {
                worstIndex = i;
            }
        }
    }

    private static int compareCandidate(
            int price,
            int durationMinutes,
            int flightCount,
            int firstFlightId,
            int secondFlightId,
            int thirdFlightId,
            Stage1Route route
    ) {
        int comparison = Integer.compare(price, route.price());
        if (comparison != 0) {
            return comparison;
        }

        comparison = Integer.compare(durationMinutes, route.durationMinutes());
        if (comparison != 0) {
            return comparison;
        }

        int commonFlightCount = Math.min(flightCount, route.flightCount());
        for (int i = 0; i < commonFlightCount; i++) {
            comparison = Integer.compare(
                    candidateFlightIdAt(i, firstFlightId, secondFlightId, thirdFlightId),
                    route.flightIdAt(i)
            );

            if (comparison != 0) {
                return comparison;
            }
        }

        return Integer.compare(flightCount, route.flightCount());
    }

    private static int candidateFlightIdAt(
            int index,
            int firstFlightId,
            int secondFlightId,
            int thirdFlightId
    ) {
        return switch (index) {
            case 0 -> firstFlightId;
            case 1 -> secondFlightId;
            case 2 -> thirdFlightId;
            default -> throw new AssertionError();
        };
    }
}
