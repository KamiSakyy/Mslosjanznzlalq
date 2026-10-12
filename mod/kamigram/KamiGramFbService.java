package org.telegram.messenger.kamigram;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import org.telegram.messenger.UserConfig;

/**
 * KAMIGRAM_FIREBASE_RTDB_R140 — фоновый сервис реалтайма Firebase.
 *
 * Push от Telegram в этом режиме не приходит (MTProto отрезан), поэтому
 * входящие сообщения держит этот сервис: он не даёт потокам Realtime
 * Database уснуть и раз в несколько секунд проверяет, что реалтайм жив.
 * Уведомление и поведение — как у штатного сервиса Telegram, интерфейс
 * приложения не меняется.
 */
public class KamiGramFbService extends Service {

    public static final String ACTION_START = "sakura.firebase.START";
    public static final String ACTION_STOP = "sakura.firebase.STOP";

    private static final int NOTIFICATION_ID = 39771;
    private static final String CHANNEL_ID = "sakura_firebase_realtime";
    private static final long WATCHDOG_MS = 20000L;
    private static final long WAKELOCK_TIMEOUT_MS = 25L * 60L * 1000L;

    private static volatile boolean running;
    private static volatile KamiGramFbService instance;

    private PowerManager.WakeLock wakeLock;
    private Thread watchdog;
    private volatile boolean stopping;

    public static boolean isRunning() {
        return running;
    }

    public static void start() {
        try {
            Context context = org.telegram.messenger.ApplicationLoader.applicationContext;
            if (context == null || !KamiGramFirebase.enabled()) {
                return;
            }
            Intent intent = new Intent(context, KamiGramFbService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    public static void stop() {
        try {
            Context context = org.telegram.messenger.ApplicationLoader.applicationContext;
            if (context == null) {
                return;
            }
            context.startService(new Intent(context, KamiGramFbService.class).setAction(ACTION_STOP));
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action) || !KamiGramFirebase.enabled()) {
            shutdown();
            return START_NOT_STICKY;
        }
        boolean foreground = false;
        try {
            Notification notification = createNotification("Реалтайм поднимается…");
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foreground = true;
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        if (!foreground) {
            shutdown();
            return START_NOT_STICKY;
        }
        running = true;
        acquireWakeLock();
        KamiGramFirebase.init(UserConfig.selectedAccount);
        startWatchdog();
        return START_STICKY;
    }

    /** Раз в 20 секунд: потоки живы? нет — поднять заново. */
    private void startWatchdog() {
        if (watchdog != null) {
            return;
        }
        watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopping && running) {
                    SystemClock.sleep(WATCHDOG_MS);
                    if (stopping || !running) {
                        return;
                    }
                    try {
                        if (!KamiGramFirebase.enabled()) {
                            shutdown();
                            return;
                        }
                        if (KamiGramFbRealtime.streamCount() == 0) {
                            KamiGramFbRealtime.restart(UserConfig.selectedAccount);
                        }
                        KamiGramFirebase.ensureTokenAsync();
                        refreshWakeLock();
                        updateNotification();
                    } catch (Throwable throwable) {
                        KamiGramLog.e(throwable);
                    }
                }
            }
        }, "kami-fb-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void shutdown() {
        stopping = true;
        running = false;
        try {
            KamiGramFirebase.shutdown(UserConfig.selectedAccount);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        releaseWakeLock();
        try {
            stopForeground(true);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        stopSelf();
        instance = null;
        watchdog = null;
        stopping = false;
    }

    @Override
    public void onDestroy() {
        running = false;
        stopping = true;
        releaseWakeLock();
        instance = null;
        super.onDestroy();
    }

    private void updateNotification() {
        try {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, createNotification(content()));
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private String content() {
        int streams = KamiGramFbRealtime.streamCount();
        long ago = KamiGramFirebase.lastEventAt();
        StringBuilder builder = new StringBuilder(streams == 1 ? "1 поток реалтайма"
            : streams + " потоков реалтайма");
        if (ago > 0L) {
            builder.append(" · событие ").append((System.currentTimeMillis() - ago) / 1000L).append(" с назад");
        }
        return builder.toString();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        try {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Firebase Realtime", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Приём сообщений через Firebase Realtime Database");
            channel.setShowBadge(false);
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.enableLights(false);
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private Notification createNotification(String content) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = null;
        PendingIntent stop = null;
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) {
                launch.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                open = PendingIntent.getActivity(this, 1, launch, flags);
            }
            stop = PendingIntent.getService(this, 2,
                new Intent(this, KamiGramFbService.class).setAction(ACTION_STOP), flags);
        } catch (Throwable ignore) {
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);
        builder.setContentTitle("Firebase Realtime")
            .setContentText(content)
            .setSmallIcon(getApplicationInfo().icon)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false);
        if (open != null) {
            builder.setContentIntent(open);
        }
        if (stop != null) {
            builder.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stop).build());
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null) {
                return;
            }
            PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
            if (powerManager == null) {
                return;
            }
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sakura:firebase-realtime");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
            wakeLock = null;
        }
    }

    private void refreshWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            } else {
                acquireWakeLock();
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable throwable) {
            KamiGramLog.e(throwable);
        }
        wakeLock = null;
    }
}
