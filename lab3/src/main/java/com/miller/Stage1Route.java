package com.miller;

public record Stage1Route(
        int price,
        int durationMinutes,
        int flightCount,
        int firstFlightId,
        int secondFlightId,
        int thirdFlightId
) implements Comparable<Stage1Route> {

    public Stage1Route {
        if (flightCount < 1 || flightCount > 3) {
            throw new IllegalArgumentException("flightCount must be between 1 and 3");
        }
    }

    public int flightIdAt(int index) {
        if (index < 0 || index >= flightCount) {
            throw new IndexOutOfBoundsException(index);
        }

        return switch (index) {
            case 0 -> firstFlightId;
            case 1 -> secondFlightId;
            case 2 -> thirdFlightId;
            default -> throw new AssertionError();
        };
    }

    @Override
    public int compareTo(Stage1Route route) {
        int comparison = Integer.compare(price, route.price);
        if (comparison != 0) {
            return comparison;
        }

        comparison = Integer.compare(durationMinutes, route.durationMinutes);
        if (comparison != 0) {
            return comparison;
        }

        int commonFlightCount = Math.min(flightCount, route.flightCount);
        for (int i = 0; i < commonFlightCount; i++) {
            comparison = Integer.compare(flightIdAt(i), route.flightIdAt(i));

            if (comparison != 0) {
                return comparison;
            }
        }

        return Integer.compare(flightCount, route.flightCount);
    }
}
