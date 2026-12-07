package kr.ac.ssu.zette;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

final class ThreadMonitor {
    private static final Map<String,String> latest = new LinkedHashMap<>();
    private static final ArrayDeque<String> history = new ArrayDeque<>();
    private static final DateTimeFormatter clock = DateTimeFormatter.ofPattern("HH:mm:ss");

    static synchronized void note(String name, String action) {
        if (!BuildConfig.DEBUG) return;
        String entry = LocalTime.now().format(clock) + "  " + action;
        latest.put(name, entry);
        history.addFirst(name + "  " + entry);
        if (history.size() > 40) history.removeLast();
    }

    static synchronized void callerEnded(String name) {
        note(name, "종료");
        latest.remove(name);
    }

    static synchronized String snapshot() {
        StringBuilder text = new StringBuilder();
        for (String name : new String[]{"서비스", "체커", "인포"})
            text.append(name).append("   ").append(latest.getOrDefault(name, "활동 기록 없음")).append('\n');
        boolean active = false;
        for (Map.Entry<String,String> e : latest.entrySet()) {
            if (e.getKey().startsWith("콜러 #")) {
                active = true;
                text.append(e.getKey()).append("   ").append(e.getValue()).append('\n');
            }
        }
        if (!active) text.append("콜러   추적 중인 일정 없음\n");
        text.append("\n최근 작업 (최신순)\n");
        for (String entry : history) text.append(entry).append('\n');
        return text.toString();
    }
}
