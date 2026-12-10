package kr.ac.ssu.zette.module;

import kr.ac.ssu.zette.route.KakaoRouteRepository;
import kr.ac.ssu.zette.route.RouteCallback;
import kr.ac.ssu.zette.route.RouteResult;

import java.util.concurrent.CompletableFuture;

final class KakaoTransitRouteSource extends TransitRouteSource {
    private final KakaoRouteRepository repository;

    KakaoTransitRouteSource() {
        this(new KakaoRouteRepository());
    }

    KakaoTransitRouteSource(KakaoRouteRepository repository) {
        this.repository = repository;
    }

    @Override
    protected boolean supportsDepartureTime() {
        return false;
    }

    @Override
    protected CompletableFuture<CheckerThread.RouteResult> getTransitRoute(
            double originLng, double originLat, double destinationLng, double destinationLat) {
        CompletableFuture<CheckerThread.RouteResult> route = new CompletableFuture<>();
        // 조회 시각을 기준으로 예상 도착 시각까지 계산한다.
        repository.getRoute(KakaoRouteRepository.TRANSIT_OR_WALK,
                originLng, originLat, destinationLng, destinationLat,
                System.currentTimeMillis(), null,
                new RouteCallback() {
                    @Override
                    public void onSuccess(RouteResult result) {
                        try {
                            route.complete(CheckerThread.RouteResult.estimate(
                                    result.totalTimeSec, transitOf(result), result.arrivalTimeMillis,
                                    result));
                        } catch (RuntimeException error) {
                            route.completeExceptionally(error);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        route.completeExceptionally(new IllegalStateException(message));
                    }
                });
        return route;
    }

    static InfoThread.TransitDetails transitOf(RouteResult result) {
        String label = result.firstLineNames == null || result.firstLineNames.isEmpty()
                ? result.firstVehicleType : String.join(", ", result.firstLineNames);
        InfoThread.Vehicle firstVehicle = label == null ? null : new InfoThread.Vehicle(label, 0L, 0L);
        int walkSeconds = result.firstBoardStopName == null ? -1 : result.walkToFirstStopSec;
        return new InfoThread.TransitDetails(result.firstBoardStopName, walkSeconds, firstVehicle, null);
    }
}
