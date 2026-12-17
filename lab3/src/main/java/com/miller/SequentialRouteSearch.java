package com.miller;

public final class SequentialRouteSearch implements Stage1Searcher {
    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final int MIN_CONNECTION_MINUTES = 60;
    private static final int MAX_CONNECTION_MINUTES = 360;

    private final Schedule schedule;
    private final ScheduleIndex index;

    public SequentialRouteSearch(Schedule schedule, ScheduleIndex index) {
        this.schedule = schedule;
        this.index = index;
    }

    @Override
    public Stage1SearchResult search(String fromCode, String toCode, int day) {
        int from = schedule.airportId(fromCode);
        int to = schedule.airportId(toCode);

        if (from < 0 || to < 0) {
            throw new IllegalArgumentException("Unknown airport");
        }

        int dayStart = day * MINUTES_PER_DAY;
        int dayEnd = dayStart + MINUTES_PER_DAY;

        int firstFlightBegin = index.lowerBound(from, dayStart);
        int firstFlightEnd = index.lowerBound(from, dayEnd);

        return searchRange(
                from,
                to,
                firstFlightBegin,
                firstFlightEnd
        );
    }

    Stage1SearchResult searchRange(int from, int to, int firstFlightBegin, int firstFlightEnd) {
        long count = 0;
        Stage1TopRoutes topRoutes = new Stage1TopRoutes();

        for (int position = firstFlightBegin; position < firstFlightEnd; position++) {
            int firstFlightId = index.flightIdAt(position);
            int firstArrivalAirport = schedule.to(firstFlightId);

            if (firstArrivalAirport != from) {
                if (firstArrivalAirport == to) {
                    count++;
                    int price = schedule.price(firstFlightId);
                    int duration = schedule.arr(firstFlightId) - schedule.dep(firstFlightId);
                    topRoutes.offer(
                            price,
                            duration,
                            1,
                            firstFlightId,
                            -1,
                            -1
                    );
                } else {
                    int earliestDeparture = schedule.arr(firstFlightId) + MIN_CONNECTION_MINUTES;
                    int latestDeparture = schedule.arr(firstFlightId) + MAX_CONNECTION_MINUTES;
                    int secondPosition = index.lowerBound(firstArrivalAirport, earliestDeparture);
                    int secondEnd = index.end(firstArrivalAirport);

                    while (secondPosition < secondEnd && index.departureAt(secondPosition) <= latestDeparture) {
                        int secondFlightId = index.flightIdAt(secondPosition);
                        int secondArrivalAirport = schedule.to(secondFlightId);

                        boolean airportRepeated =
                                secondArrivalAirport == from || secondArrivalAirport == firstArrivalAirport;

                        if (!airportRepeated) {
                            if (secondArrivalAirport == to) {
                                count++;
                                int price = schedule.price(firstFlightId) + schedule.price(secondFlightId);
                                int duration = schedule.arr(secondFlightId) - schedule.dep(firstFlightId);
                                topRoutes.offer(
                                        price,
                                        duration,
                                        2,
                                        firstFlightId,
                                        secondFlightId,
                                        -1
                                );
                            } else {
                                int thirdEarliestDeparture = schedule.arr(secondFlightId) + MIN_CONNECTION_MINUTES;
                                int thirdLatestDeparture = schedule.arr(secondFlightId) + MAX_CONNECTION_MINUTES;
                                int thirdPosition = index.segmentLowerBound(
                                        secondArrivalAirport,
                                        to,
                                        thirdEarliestDeparture
                                );
                                int thirdEnd = index.segmentEnd(secondArrivalAirport, to);

                                while (thirdPosition < thirdEnd
                                        && index.segmentDepartureAt(thirdPosition) <= thirdLatestDeparture) {
                                    int thirdFlightId = index.segmentFlightIdAt(thirdPosition);
                                    int thirdArrivalAirport = schedule.to(thirdFlightId);

                                    boolean thirdAirportRepeated = thirdArrivalAirport == from
                                            || thirdArrivalAirport == firstArrivalAirport
                                            || thirdArrivalAirport == secondArrivalAirport;

                                    if (!thirdAirportRepeated && thirdArrivalAirport == to) {
                                        count++;
                                        int price = schedule.price(firstFlightId) + schedule.price(secondFlightId)
                                                + schedule.price(thirdFlightId);
                                        int duration = schedule.arr(thirdFlightId) - schedule.dep(firstFlightId);
                                        topRoutes.offer(
                                                price,
                                                duration,
                                                3,
                                                firstFlightId,
                                                secondFlightId,
                                                thirdFlightId
                                        );
                                    }
                                    thirdPosition++;
                                }
                            }
                        }
                        secondPosition++;
                    }
                }
            }
        }
        return new Stage1SearchResult(count, topRoutes.sorted());
    }

}
