package com.miller;

import java.util.Arrays;

public final class ScheduleIndex {
    private final int[] offsets;
    private final long[] flights;

    private final int airportCount;
    private final int[] segmentOffsets;
    private final long[] segmentFlights;

    public ScheduleIndex(Schedule schedule) {
        int[] counts = new int[schedule.nAirports];
        for (int flightId = 0; flightId < schedule.nFlights; flightId++) {
            counts[schedule.from(flightId)]++;
        }

        offsets = new int[schedule.nAirports + 1];
        for (int airportId = 0; airportId < schedule.nAirports; airportId++) {
            offsets[airportId + 1] = offsets[airportId] + counts[airportId];
        }

        flights = new long[schedule.nFlights];
        int[] positions = Arrays.copyOf(offsets, schedule.nAirports);
        for (int flightId = 0; flightId < schedule.nFlights; flightId++) {
            int from = schedule.from(flightId);
            int position = positions[from]++;

            flights[position] = pack(schedule.dep(flightId), flightId);
        }

        for (int airportId = 0; airportId < schedule.nAirports; airportId++) {
            Arrays.sort(flights, offsets[airportId], offsets[airportId + 1]);
        }

        airportCount = schedule.nAirports;
        int segmentCount = airportCount * airportCount;
        int[] segmentCounts = new int[segmentCount];
        for (int flightId = 0; flightId < schedule.nFlights; flightId++) {
            int segment = segmentId(schedule.from(flightId), schedule.to(flightId));
            segmentCounts[segment]++;
        }

        segmentOffsets = new int[segmentCount + 1];
        for (int segment = 0; segment < segmentCount; segment++) {
            segmentOffsets[segment + 1] = segmentOffsets[segment] + segmentCounts[segment];
        }

        segmentFlights = new long[schedule.nFlights];
        int[] segmentPositions = Arrays.copyOf(segmentOffsets, segmentCount);
        for (int flightId = 0; flightId < schedule.nFlights; flightId++) {
            int segment = segmentId(schedule.from(flightId), schedule.to(flightId));
            int segmentPosition = segmentPositions[segment]++;
            segmentFlights[segmentPosition] = pack(schedule.dep(flightId), flightId);
        }

        for (int segment = 0; segment < segmentCount; segment++) {
            Arrays.sort(segmentFlights, segmentOffsets[segment], segmentOffsets[segment + 1]);
        }
    }

    public int lowerBound(int airportId, int minDeparture) {
        int low = begin(airportId);
        int high = end(airportId);

        while (low < high) {
            int middle = low + (high - low) / 2;

            if (departureAt(middle) < minDeparture) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    public int segmentLowerBound(int fromAirportId, int toAirportId, int minDeparture) {
        int low = segmentBegin(fromAirportId, toAirportId);
        int high = segmentEnd(fromAirportId, toAirportId);

        while (low < high) {
            int middle = low + (high - low) / 2;

            if (segmentDepartureAt(middle) < minDeparture) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }


    public int begin(int airportId) {
        return offsets[airportId];
    }

    public int end(int airportId) {
        return offsets[airportId + 1];
    }

    public int flightIdAt(int position) {
        return unpackFlightId(flights[position]);
    }

    public int departureAt(int position) {
        return unpackDeparture(flights[position]);
    }

    public int segmentBegin(int fromAirportId, int toAirportId) {
        int segment = segmentId(fromAirportId, toAirportId);
        return segmentOffsets[segment];
    }

    public int segmentEnd(int fromAirportId, int toAirportId
    ) {
        int segment = segmentId(fromAirportId, toAirportId);
        return segmentOffsets[segment + 1];
    }

    public int segmentFlightIdAt(int position) {
        return unpackFlightId(segmentFlights[position]);
    }

    public int segmentDepartureAt(int position) {
        return unpackDeparture(segmentFlights[position]);
    }

    private int segmentId(int fromAirportId, int toAirportId) {
        return fromAirportId * airportCount + toAirportId;
    }

    private static long pack(int departure, int flightId) {
        return ((long) departure << 32) | Integer.toUnsignedLong(flightId);
    }

    private static int unpackDeparture(long value) {
        return (int) (value >>> 32);
    }

    private static int unpackFlightId(long value) {
        return (int) value;
    }
}
