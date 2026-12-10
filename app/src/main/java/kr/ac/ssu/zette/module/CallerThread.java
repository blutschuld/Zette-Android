package kr.ac.ssu.zette.module;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.PowerManager;
import android.util.Log;

import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import kr.ac.ssu.zette.widget.ZetteWidget;

/** 일정 하나의 출발까지 추적한다. 알림 뒤에는 확정한 경로를 InfoThread에 넘긴다. */
public final class CallerThread extends Thread {
    private static final String TAG = "CallerThread";
    private static final String PREFS = "departure_reminder_state";
    private static final String LEGACY_SENT = "last_notified_occurrence";
    private static final String SENT_PREFIX = "notified:";
    private static final long MINUTE = 60_000L;
    private static final long NOTICE = 5 * MINUTE;
    private static final long COORDINATE_ONLY_NOTICE = 10 * MINUTE;
    private static final long RETRY_INTERVAL = MINUTE;
    private static final long FINAL_CHECK_INTERVAL = 30_000L;
    private static final long REALTIME_TIMEOUT = 12_000L;

    private final Context context;
    private final GpsReader gpsReader;
    private final CheckerThread.RouteSource routes;
    private final RealtimeDeparturePlanner realtimePlanner;
    private final InfoThread guidance;
    private final Consumer<CallerThread> onFinished;
    private final Object refreshLock = new Object();
    private final String eventId;
    private final long notice;

    private boolean refreshRequested;
    private CheckerThread.Event event;
    private CheckerThread.Plan plan;
    private boolean noOnTimeRoute;
    private boolean live;
    private boolean handedOff;

    CallerThread(Context context, GpsReader gpsReader, CheckerThread.RouteSource routes,
            CheckerThread.Event event, CheckerThread.Plan plan, RealtimeTransitApi realtime,
            InfoThread guidance, Consumer<CallerThread> onFinished) {
        super("departure-" + event.id);
        this.context = context.getApplicationContext();
        this.gpsReader = gpsReader;
        this.routes = routes;
        this.realtimePlanner = realtime == null ? null : new RealtimeDeparturePlanner(realtime);
        this.guidance = guidance;
        this.onFinished = onFinished;
        this.eventId = event.id;
        this.event = event;
        this.plan = plan;
        this.notice = routes instanceof TransitRouteSource && !(routes instanceof KakaoTransitRouteSource)
                && !((TransitRouteSource) routes).supportsDepartureTime() ? COORDINATE_ONLY_NOTICE : NOTICE;
    }

    String eventId() {
        return eventId;
    }

    void requestRefresh() {
        synchronized (refreshLock) {
            refreshRequested = true;
            refreshLock.notifyAll();
        }
    }

    @Override
    public void run() {
        PowerManager power = context.getSystemService(PowerManager.class);
        PowerManager.WakeLock wake = power == null ? null
                : power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zette:caller");
        try {
            if (wake != null) wake.acquire(Math.max(MINUTE, event.start - System.currentTimeMillis() + MINUTE));
            track();
        } finally {
            if (wake != null && wake.isHeld()) wake.release();
            if (!handedOff) {
                LiveDeparture.clear(eventId);
                refreshWidget();
            }
            onFinished.accept(this);
        }
    }

    private void track() {
        while (!isInterrupted()) {
            try {
                long now = System.currentTimeMillis();
                CheckerThread.Event updated = CheckerThread.readTrackedEvent(context, now, event);
                if (updated == null || !updated.eligibleForDeparture || wasNotified(context, updated)) return;
                if (updated.start != event.start || updated.bufferMillis != event.bufferMillis
                        || updated.destLng != event.destLng || updated.destLat != event.destLat
                        || !Objects.equals(updated.destination, event.destination)) {
                    plan = null;
                    live = false;
                    noOnTimeRoute = false;
                    LiveDeparture.clear(eventId);
                }
                event = updated;

                synchronized (refreshLock) {
                    if (isInterrupted()) return;
                    if (refreshRequested) {
                        refreshRequested = false;
                        plan = null;
                        live = false;
                        noOnTimeRoute = false;
                    } else if (notifyIfDue(now)) {
                        return;
                    }
                }

                long checkStartedAt = now;
                long noticeAt = plan == null ? Long.MAX_VALUE : plan.departAtMillis - notice;
                long deadline = noticeAt > now ? Math.min(noticeAt, event.start) : event.start;
                CheckerThread.Plan prior = plan;
                boolean priorLate = noOnTimeRoute;
                boolean priorLive = live;
                boolean refreshed = recalculate(deadline);
                now = System.currentTimeMillis();

                synchronized (refreshLock) {
                    if (isInterrupted()) return;
                    if (refreshRequested) {
                        plan = null;
                        live = false;
                        noOnTimeRoute = false;
                        continue;
                    }
                    if (prior != null && checkStartedAt < noticeAt && now >= noticeAt
                            && !noOnTimeRoute && plan != null && plan.departAtMillis > prior.departAtMillis) {
                        plan = prior;
                        noOnTimeRoute = priorLate;
                        live = priorLive;
                        refreshed = false;
                    }
                }

                // Room access and widget refresh can invoke schedule callbacks, so keep them outside refreshLock.
                if (plan != null && refreshed) {
                    CheckerThread.saveComputed(context, event, plan, noOnTimeRoute, now);
                    LiveDeparture.publish(LiveDeparture.from(eventId, plan, live, noOnTimeRoute, now));
                    refreshWidget();
                }

                synchronized (refreshLock) {
                    if (isInterrupted()) return;
                    if (refreshRequested) continue;
                    if (notifyIfDue(now)) return;
                }
                long next = checkStartedAt + checkDelay(plan, checkStartedAt, notice);
                if (plan != null && plan.departAtMillis - notice > now) {
                    next = Math.min(next, plan.departAtMillis - notice);
                }
                long remaining = Math.min(next, event.start) - System.currentTimeMillis();
                if (remaining <= 0 && System.currentTimeMillis() < event.start && !refreshed) {
                    remaining = Math.min(FINAL_CHECK_INTERVAL, event.start - System.currentTimeMillis());
                }
                waitForRefresh(remaining);
            } catch (InterruptedException e) {
                interrupt();
                return;
            } catch (RuntimeException e) {
                Log.w(TAG, "출발 알림 확인 실패", e);
                if (System.currentTimeMillis() >= event.start) return;
                try {
                    waitForRefresh(RETRY_INTERVAL);
                } catch (InterruptedException interrupted) {
                    interrupt();
                    return;
                }
            }
        }
    }

    private boolean recalculate(long deadline) throws InterruptedException {
        try {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return false;
            GpsReader.Result gps = gpsReader.read(Math.min(CheckerThread.GPS_TIMEOUT, remaining));
            if (isInterrupted()) throw new InterruptedException();
            if (!gps.isSuccess()) return false;
            Location origin = gps.location;
            long now = System.currentTimeMillis();
            if (now >= deadline) return false;
            CheckerThread.RouteResult route = routes.find(origin.getLongitude(), origin.getLatitude(),
                    event.destLng, event.destLat, now, event.start)
                    .get(Math.min(CheckerThread.ROUTE_TIMEOUT, deadline - now), TimeUnit.MILLISECONDS);
            now = System.currentTimeMillis();
            CheckerThread.Plan estimate = CheckerThread.selectCallerPlan(event, route, now);
            if (estimate == null) return false;
            if (realtimePlanner == null || route.primaryRoute == null
                    || "WALK".equals(route.primaryRoute.mode) || now >= deadline) {
                plan = estimate;
                live = false;
                noOnTimeRoute = false;
                return true;
            }
            RealtimeDeparturePlanner.Selection selection = realtimePlanner.select(event, route,
                    Math.min(deadline, now + REALTIME_TIMEOUT));
            noOnTimeRoute = selection.allRoutesBlocked;
            if (selection.plan != null) {
                plan = selection.plan;
                live = true;
                return true;
            }
            if (noOnTimeRoute || plan == null || estimate.departAtMillis < plan.departAtMillis) {
                plan = estimate;
                live = false;
                return true;
            }
            return false;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            Log.w(TAG, "경로 재계산 실패", e);
            return false;
        }
    }

    static long checkDelay(CheckerThread.Plan plan, long now, long notice) {
        if (plan == null) return RETRY_INTERVAL;
        long untilDeparture = plan.departAtMillis - now;
        long untilNotice = untilDeparture - notice;
        if (untilNotice <= 0) return FINAL_CHECK_INTERVAL;

        long interval;
        if (untilDeparture > 30 * MINUTE) {
            interval = Math.min(5 * MINUTE, untilDeparture - 30 * MINUTE);
        } else if (untilDeparture > 15 * MINUTE) {
            interval = Math.min(2 * MINUTE, untilDeparture - 15 * MINUTE);
        } else {
            interval = FINAL_CHECK_INTERVAL;
        }
        return Math.min(interval, untilNotice);
    }

    private void waitForRefresh(long millis) throws InterruptedException {
        synchronized (refreshLock) {
            if (!refreshRequested && millis > 0) {
                refreshLock.wait(millis);
            }
            refreshRequested = false;
        }
    }

    private boolean notifyIfDue(long now) {
        if (isInterrupted() || refreshRequested || plan == null || now >= event.start
                || !(plan.estimated || now <= plan.departAtMillis)
                || !notificationDue(plan.departAtMillis, notice, noOnTimeRoute, now)) return false;
        String title = event.title == null ? "출발 알림" : event.title;
        if (!DepartureNotifier.show(context, plan.occurrenceId(), title, message(now), false)) return false;
        rememberNotification(context, plan.occurrenceId(), event.start, now);
        if (!noOnTimeRoute) {
            LiveDeparture.Snapshot snapshot = LiveDeparture.current(eventId);
            handedOff = guidance.follow(event, plan, live, snapshot == null ? now : snapshot.updatedAtMillis);
        }
        return true;
    }

    static boolean notificationDue(long departure, long notice, boolean blocked, long now) {
        return blocked || now >= departure - notice;
    }

    private static void rememberNotification(Context context, String occurrence, long start, long now) {
        SharedPreferences state = prefs(context);
        SharedPreferences.Editor editor = state.edit();
        state.getAll().forEach((key, value) -> {
            if ((key.startsWith(SENT_PREFIX) || key.startsWith("follow:") || key.startsWith("followcap:"))
                    && value instanceof Long && (Long) value < now) editor.remove(key);
        });
        editor.putLong(SENT_PREFIX + occurrence, start).apply();
    }

    private void refreshWidget() {
        try {
            ZetteWidget.update(context);
        } catch (RuntimeException e) {
            Log.w(TAG, "위젯 갱신 실패", e);
        }
    }

    static boolean wasNotified(Context context, CheckerThread.Event event) {
        String occurrence = event.id + ":" + event.start;
        SharedPreferences state = prefs(context);
        return state.contains(SENT_PREFIX + occurrence)
                || occurrence.equals(state.getString(LEGACY_SENT, ""));
    }

    private String message(long now) {
        if (noOnTimeRoute) return "지금 출발해도 목표 시각까지 도착하기 어려워요.";
        long untilDeparture = plan.departAtMillis - now;
        String leave = untilDeparture <= 0L ? "지금 출발하세요"
                : "약 " + minutes(untilDeparture) + "분 뒤 출발하세요";
        EventItinerary.Ride ride = live && plan.itinerary != null
                && !plan.itinerary.rides.isEmpty() ? plan.itinerary.rides.get(0) : null;
        if (plan.itinerary != null && "WALK".equals(plan.itinerary.route.mode)) {
            return "도보 경로 기준 · " + leave + ".";
        }
        if (ride == null) return "예상 경로 기준 · " + leave + ".";
        String line = "BUS".equals(ride.segment.type) ? ride.line + "번 버스" : ride.line;
        return leave + " · " + line + " " + minutes(Math.max(0L, ride.boardAt - now)) + "분 뒤 도착";
    }

    private static long minutes(long millis) {
        return (millis + MINUTE - 1L) / MINUTE;
    }

    static void clearNotified(Context context) {
        prefs(context).edit().clear().apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
