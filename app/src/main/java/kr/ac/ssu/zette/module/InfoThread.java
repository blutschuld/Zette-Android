package kr.ac.ssu.zette.module;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import kr.ac.ssu.zette.data.local.ZetteData;
import kr.ac.ssu.zette.dto.Schedule;
import kr.ac.ssu.zette.dto.ScheduleKey;
import kr.ac.ssu.zette.widget.ZetteWidget;

/** 알림 때 저장한 탑승 계획을 기준으로 다음 승차·하차·환승을 안내한다. */
public final class InfoThread implements AutoCloseable {
    private static final long MINUTE = 60_000L;
    private static final long ALIGHT_LEAD = 2 * MINUTE;
    private final Context context;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final Map<String, Guidance> journeys = new HashMap<>();
    private boolean closed;

    InfoThread(Context context) {
        this.context = context;
        worker.setRemoveOnCancelPolicy(true);
    }

    synchronized boolean follow(CheckerThread.Event event, CheckerThread.Plan plan,
            boolean live, long updatedAt) {
        EventItinerary itinerary = plan.itinerary;
        if (closed || itinerary == null || itinerary.rides.isEmpty()
                || itinerary.arrivalAt <= System.currentTimeMillis()) return false;
        Guidance previous = journeys.get(event.id);
        if (previous != null) previous.finish();
        Guidance guide = new Guidance(event, plan, live, updatedAt);
        journeys.put(event.id, guide);
        guide.schedule(0L);
        return true;
    }

    @Override
    public synchronized void close() {
        closed = true;
        for (Guidance guide : new ArrayList<>(journeys.values())) guide.finish();
        worker.shutdownNow();
    }

    static long alightNoticeAt(EventItinerary.Ride ride) {
        long off = ride.boardAt + ride.segment.durationSec * 1000L;
        return Math.max(ride.boardAt, off - ALIGHT_LEAD);
    }

    private final class Guidance implements Runnable {
        private final CheckerThread.Event event;
        private final CheckerThread.Plan plan;
        private final EventItinerary itinerary;
        private final boolean live;
        private final long updatedAt;
        private final PowerManager.WakeLock wake;
        private ScheduledFuture<?> task;
        private int nextAlight;
        private EventItinerary.Ride shown;
        private boolean published;

        Guidance(CheckerThread.Event event, CheckerThread.Plan plan, boolean live, long updatedAt) {
            this.event = event;
            this.plan = plan;
            this.itinerary = plan.itinerary;
            this.live = live;
            this.updatedAt = updatedAt;
            PowerManager power = context.getSystemService(PowerManager.class);
            wake = power == null ? null
                    : power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zette:itinerary");
            if (wake != null) wake.acquire(Math.max(MINUTE, itinerary.arrivalAt - System.currentTimeMillis() + MINUTE));
        }

        void schedule(long delay) {
            synchronized (InfoThread.this) {
                if (journeys.get(event.id) == this && !closed) {
                    task = worker.schedule(this, Math.max(100L, delay), TimeUnit.MILLISECONDS);
                }
            }
        }

        void finish() {
            synchronized (InfoThread.this) {
                if (!journeys.remove(event.id, this)) return;
                if (task != null) task.cancel(false);
                if (wake != null && wake.isHeld()) wake.release();
                LiveDeparture.clear(event.id);
            }
        }

        @Override
        public void run() {
            long now = System.currentTimeMillis();
            try {
                if (now >= itinerary.arrivalAt || !stillScheduled()) {
                    finish();
                    refreshWidget();
                    return;
                }
                EventItinerary.Ride next = itinerary.nextRide(now);
                boolean displayChanged = false;
                synchronized (InfoThread.this) {
                    if (closed || journeys.get(event.id) != this) return;
                    if (!published || next != shown) {
                        published = true;
                        shown = next;
                        LiveDeparture.publish(LiveDeparture.afterNotice(
                                event.id, plan, next, live, updatedAt));
                        displayChanged = true;
                    }
                    notifyAlight(now);
                }
                if (displayChanged) refreshWidget();
                schedule(nextUpdate(now) - System.currentTimeMillis());
            } catch (RuntimeException error) {
                Log.w("InfoThread", "알림 후 일정 안내 갱신 실패", error);
                if (System.currentTimeMillis() >= itinerary.arrivalAt) finish();
                else schedule(MINUTE);
            }
        }

        private boolean stillScheduled() {
            Schedule record = ZetteData.get(context).scheduleSource().get(ScheduleKey.decode(event.id));
            CheckerThread.Event current = record == null ? null : CheckerThread.Event.of(record);
            return current != null && current.eligibleForDeparture && current.start == event.start
                    && current.bufferMillis == event.bufferMillis
                    && current.destLng == event.destLng && current.destLat == event.destLat;
        }

        private long nextUpdate(long now) {
            long next = Math.min(itinerary.arrivalAt, now + MINUTE);
            if (shown != null) next = Math.min(next, shown.boardAt + 1L);
            if (nextAlight < itinerary.rides.size()) {
                next = Math.min(next, alightNoticeAt(itinerary.rides.get(nextAlight)));
            }
            return next;
        }

        private void notifyAlight(long now) {
            List<EventItinerary.Ride> rides = itinerary.rides;
            while (nextAlight < rides.size() && now >= alightNoticeAt(rides.get(nextAlight))) {
                EventItinerary.Ride ride = rides.get(nextAlight++);
                long off = ride.boardAt + ride.segment.durationSec * 1000L;
                if (now >= off || ride.segment.alightStopName == null
                        || ride.segment.alightStopName.isEmpty()) continue;
                EventItinerary.Ride transfer = nextAlight < rides.size() ? rides.get(nextAlight) : null;
                String message = ride.segment.alightStopName + " 하차 예정";
                if (transfer != null) {
                    String line = transfer.line == null ? "다음 교통편" : transfer.line;
                    message += " · " + (transfer.segment.boardStopName == null ? "" : transfer.segment.boardStopName + "에서 ")
                            + line + " 환승 예정 (약 " + (Math.max(0L, transfer.boardAt - now) + MINUTE - 1) / MINUTE
                            + "분 뒤 승차)";
                }
                // 출발 알림과 다른 태그로 보내야 실제로 다시 알림이 울릴 수 있다.
                DepartureNotifier.show(context, plan.occurrenceId() + ":alight:" + nextAlight,
                        "곧 내려요", message, false);
            }
        }
    }

    private void refreshWidget() {
        try {
            ZetteWidget.update(context);
        } catch (RuntimeException error) {
            Log.w("InfoThread", "위젯 갱신 실패", error);
        }
    }

    /** 시각이 없으면 0을, 노선 표시명이 없으면 null을 사용한다. */
    public static final class Vehicle {
        public final String label;
        public final long boardAtMillis;
        public final long arrivesAtMillis;

        public Vehicle(String label, long boardAtMillis, long arrivesAtMillis) {
            this.label = label;
            this.boardAtMillis = boardAtMillis;
            this.arrivesAtMillis = arrivesAtMillis;
        }
    }

    /** 출발지에서 처음 탑승하는 정류장과 교통편의 정보. 도보 시간이 없으면 -1을 사용한다. */
    public static final class TransitDetails {
        public final String boardingStop;
        public final int walkToStopSeconds;
        public final Vehicle firstVehicle;
        public final Vehicle followingVehicle;

        public TransitDetails(String boardingStop, int walkToStopSeconds,
                Vehicle firstVehicle, Vehicle followingVehicle) {
            this.boardingStop = boardingStop;
            this.walkToStopSeconds = walkToStopSeconds;
            this.firstVehicle = firstVehicle;
            this.followingVehicle = followingVehicle;
        }
    }
}
