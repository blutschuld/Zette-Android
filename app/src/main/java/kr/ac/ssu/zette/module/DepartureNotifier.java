package kr.ac.ssu.zette.module;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.Locale;

import kr.ac.ssu.zette.R;
import kr.ac.ssu.zette.data.local.SettingsStore;

/** 출발 알림 표시. 화면·진동·음성 설정을 따르고, 누르면 앱을 연다. */
final class DepartureNotifier {
    private static final String LEGACY_CHANNEL = "departure_reminders";
    private static final String CHANNEL_POPUP = "departure_popup";
    private static final String CHANNEL_QUIET = "departure_quiet";
    private static final int NOTIFICATION_ID = 2301;

    private DepartureNotifier() {
    }

    /** silent면 같은 알림의 내용만 소리·진동·음성 없이 고친다. 표시했으면 true. */
    static boolean show(Context context, String occurrence, String title, String message, boolean silent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return false;
        SettingsStore settings = SettingsStore.getInstance(context);
        String channel = settings.isScreenAlertEnabled() ? CHANNEL_POPUP : CHANNEL_QUIET;
        createChannels(manager);
        if (manager.getNotificationChannel(channel).getImportance()
                == NotificationManager.IMPORTANCE_NONE) return false;

        Notification.Builder builder = new Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notifications)
                .setContentTitle(title)
                .setContentText(message)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true);
        PendingIntent open = openApp(context, occurrence.hashCode());
        if (open != null) builder.setContentIntent(open);
        manager.notify(occurrence, NOTIFICATION_ID, builder.build());
        if (silent) return true;

        if (settings.isVibrationEnabled()) vibrate(context);
        if (settings.isVoiceEnabled()) speak(context, title + ". " + message);
        return true;
    }

    // 떠 있는 알림을 덮어쓰면 setOnlyAlertOnce 때문에 울리지 않는다. 새로 울려야 할 때 먼저 지운다
    static void cancel(Context context, String occurrence) {
        context.getSystemService(NotificationManager.class).cancel(occurrence, NOTIFICATION_ID);
    }

    static PendingIntent openApp(Context context, int requestCode) {
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch == null) return null;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return PendingIntent.getActivity(context, requestCode, launch,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // 화면 알림 설정은 팝업/조용히 채널로 나눈다. 진동은 설정에 따라 직접 울린다.
    private static void createChannels(NotificationManager manager) {
        if (manager.getNotificationChannel(LEGACY_CHANNEL) != null) {
            manager.deleteNotificationChannel(LEGACY_CHANNEL);
        }
        NotificationChannel popup = new NotificationChannel(
                CHANNEL_POPUP, "출발 알림", NotificationManager.IMPORTANCE_HIGH);
        popup.enableVibration(false);
        NotificationChannel quiet = new NotificationChannel(
                CHANNEL_QUIET, "출발 알림 (조용히)", NotificationManager.IMPORTANCE_LOW);
        quiet.enableVibration(false);
        manager.createNotificationChannel(popup);
        manager.createNotificationChannel(quiet);
    }

    private static void vibrate(Context context) {
        Vibrator vibrator = context.getSystemService(Vibrator.class);
        if (vibrator != null && vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400}, -1));
        }
    }

    // TextToSpeech는 메인 스레드에서 만들고, 읽기가 끝나면 바로 해제한다
    private static void speak(Context context, String text) {
        new Handler(Looper.getMainLooper()).post(() -> {
            TextToSpeech[] tts = new TextToSpeech[1];
            tts[0] = new TextToSpeech(context, status -> {
                if (status != TextToSpeech.SUCCESS) {
                    tts[0].shutdown();
                    return;
                }
                tts[0].setLanguage(Locale.KOREAN);
                tts[0].setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        tts[0].shutdown();
                    }

                    @Override
                    public void onError(String utteranceId) {
                        tts[0].shutdown();
                    }
                });
                if (tts[0].speak(text, TextToSpeech.QUEUE_FLUSH, null, "departure")
                        != TextToSpeech.SUCCESS) {
                    tts[0].shutdown();
                }
            });
        });
    }
}
