package kr.ac.ssu.zette.module;

import java.util.concurrent.CompletableFuture;

/** 팀의 대중교통 API를 연결하는 Java 클래스. */
public class TransitRouteSource implements CheckerThread.RouteSource {

    @Override
    public final CompletableFuture<CheckerThread.RouteResult> find(
            double originLng, double originLat, double destinationLng, double destinationLat,
            long earliestDepartureMillis, long arriveByMillis) {
        try {
            return getTransitRoute(originLng, originLat, destinationLng, destinationLat);
        } catch (RuntimeException error) {
            return failedRoute(error);
        }
    }

    /** Override to return false when the team API accepts only the four coordinates. */
    protected boolean supportsDepartureTime() {
        return true;
    }

    /** Overrides the single route lookup made by find(). */
    protected CompletableFuture<CheckerThread.RouteResult> getTransitRoute(
            double originLng, double originLat, double destinationLng, double destinationLat) {
        return unavailable("getTransitRoute");
    }

    /**
     * 오버라이드에서 getRoute("TRANSIT", ...) 콜백을 Future로 전달한다.
     * 이동 시간만 있으면 RouteResult.estimate(totalTimeSec)를 반환한다.
     * 시간표 조회가 가능하면 요청한 출발 기준 시각 이후에 출발하는 API 응답을
     * RouteResult.scheduled(trips)로 반환한다. 현재 find()에서는 이 오버로드를 사용하지 않는다.
     * UI에 필요한 정류장·도보·실시간 도착 정보는 Trip 또는 estimate의 TransitDetails에 담는다.
     */
    protected CompletableFuture<CheckerThread.RouteResult> getTransitRoute(
            double originLng, double originLat, double destinationLng, double destinationLat,
            long earliestDepartureMillis, long arriveByMillis) {
        return unavailable("getTransitRoute");
    }

    private static <T> CompletableFuture<T> unavailable(String method) {
        return failedRoute(new UnsupportedOperationException(method + " 연결 필요"));
    }

    private static <T> CompletableFuture<T> failedRoute(RuntimeException error) {
        CompletableFuture<T> result = new CompletableFuture<>();
        result.completeExceptionally(error);
        return result;
    }
}
