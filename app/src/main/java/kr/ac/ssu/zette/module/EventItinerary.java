package kr.ac.ssu.zette.module;

import kr.ac.ssu.zette.route.RouteResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 알림을 계산한 시점의 경로와 탑승 시각을 함께 보관한다. */
final class EventItinerary {
    static final class Ride {
        final RouteResult.Segment segment;
        final String line;
        final long boardAt;
        final Long vehicleAt;
        final boolean forecast;

        Ride(RouteResult.Segment segment, String line, long boardAt, Long vehicleAt, boolean forecast) {
            this.segment = segment;
            this.line = line;
            this.boardAt = boardAt;
            this.vehicleAt = vehicleAt;
            this.forecast = forecast;
        }
    }

    final RouteResult route;
    final long arrivalAt;
    final List<Ride> rides;
    // 첫 정류장 도착 예정 (실시간, 최대 3대)과 그 정류장까지 걷는 시간. 모르면 빈 목록, -1
    final List<RealtimeTransitApi.Arrival> firstStop;
    final long walkToStopMillis;

    EventItinerary(RouteResult route, long arrivalAt, List<Ride> rides) {
        this(route, arrivalAt, rides, Collections.emptyList(), -1L);
    }

    EventItinerary(RouteResult route, long arrivalAt, List<Ride> rides,
            List<RealtimeTransitApi.Arrival> firstStop, long walkToStopMillis) {
        this.route = route;
        this.arrivalAt = arrivalAt;
        this.rides = Collections.unmodifiableList(new ArrayList<>(rides));
        this.firstStop = Collections.unmodifiableList(new ArrayList<>(firstStop));
        this.walkToStopMillis = walkToStopMillis;
    }

    Ride nextRide(long now) {
        if (now >= arrivalAt) return null;
        for (Ride ride : rides) {
            if (ride.boardAt >= now) return ride;
        }
        return null;
    }

    static EventItinerary estimate(RouteResult route, long departAt) {
        List<Ride> rides = new ArrayList<>();
        long travel = CheckerThread.estimateTravelMillis(route);
        long outerWalk = route.totalTimeSec;
        for (RouteResult.Segment segment : route.getSegments()) outerWalk -= segment.durationSec;
        long initialWalk = Math.min(Math.max(0L, outerWalk), Math.max(0L, route.walkToFirstStopSec));
        long at = departAt + initialWalk * 1000L;
        for (RouteResult.Segment segment : route.getSegments()) {
            if ("BUS".equals(segment.type) || "SUBWAY".equals(segment.type)) {
                String line = segment.lineNames.isEmpty() ? null : String.join(", ", segment.lineNames);
                rides.add(new Ride(segment, line, at, null, true));
            }
            at += segment.durationSec * 1000L;
        }
        return new EventItinerary(route, departAt + travel, rides);
    }
}
