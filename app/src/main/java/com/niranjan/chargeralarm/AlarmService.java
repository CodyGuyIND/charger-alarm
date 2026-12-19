package com.niranjan.chargeralarm;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Foreground service. Two modes:
 *  - MONITOR: persistent "Alarm armed" notification while the charger is
 *    connected (started on POWER_CONNECTED).
 *  - ALARM: max alarm-stream volume, looping siren, repeating vibration,
 *    full-screen AlarmActivity. Runs until ACTION_USER_PRESENT.
 */
public class AlarmService extends Service {

    public static final String ACTION_START_MONITOR =
            "com.niranjan.chargeralarm.START_MONITOR";
    public static final String ACTION_TRIGGER_ALARM =
            "com.niranjan.chargeralarm.TRIGGER_ALARM";
    public static final String ACTION_STOP =
            "com.niranjan.chargeralarm.STOP";
    public static final String ACTION_TEST_ALARM =
            "com.niranjan.chargeralarm.TEST_ALARM";

    public static final String CHANNEL_MONITOR = "charger_alarm_monitor";
    public static final String CHANNEL_ALARM = "charger_alarm_alert";

    private static final int NOTIF_MONITOR = 1;
    private static final int NOTIF_ALARM = 2;

    private MediaPlayer player;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;
    private boolean alarming = false;
    private boolean testMode = false;
    private ThiefPhotos thiefPhotos;

    // Unlock poll: USER_PRESENT is a broadcast, and on some phones
    // (Vivo background restrictions, trust-agent unlocks) it is delayed
    // or never delivered — the siren then keeps sounding after the user
    // unlocks until the app is opened. While alarming, check the lock
    // state directly every 2s instead of trusting the broadcast alone.
    private final Handler unlockPollHandler = new Handler(Looper.getMainLooper());
    private final Runnable unlockPoll = new Runnable() {
        @Override
        public void run() {
            if (!alarming) return;
            if (isUnlockedAndInUse()) {
                DiagLog.add("SVC poll: unlocked, stopping siren");
                stopAlarmAndDisarm();
                return;
            }
            unlockPollHandler.postDelayed(this, 2000);
        }
    };

    // Unlocked = a secure lock is set, the keyguard is gone, and the
    // screen is on (someone is actually using the phone). Screen-off
    // never counts — the siren must keep sounding while the phone sits
    // locked on a table.
    private boolean isUnlockedAndInUse() {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return km != null && km.isDeviceSecure() && !km.isKeyguardLocked()
                && pm != null && pm.isInteractive();
    }
    private final Handler testHandler = new Handler(Looper.getMainLooper());
    private final Runnable stopTestRunnable = new Runnable() {
        @Override
        public void run() {
            stopTestSiren();
        }
    };

    private final BroadcastReceiver userPresentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                DiagLog.add("SVC unlock seen, alarming=" + alarming);
                // Unlock stops the SIREN — but only if it is sounding.
                // If the service is merely monitoring (armed, charger
                // connected, no siren), an unlock must NOT disarm it:
                // the old unconditional disarm here is what kept flipping
                // a freshly armed alarm back to Disarmed on unlock.
                if (alarming) {
                    stopAlarmAndDisarm();
                }
            }
        }
    };

    // The service itself watches for the charger being unplugged. This is
    // the reliable trigger path: the service is already running in the
    // foreground, so it can start the siren directly — no background
    // service-start restriction (Android 12+) and no dependence on the
    // manifest receiver or the notification permission. The manifest
    // receiver stays as a backup for when the service was killed.
    private final BroadcastReceiver powerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) {
                return;
            }
            DiagLog.add("SVC unplug seen, alarming=" + alarming
                    + " unattended=" + isUnattended());
            if (alarming) return; // Already sounding.
            if (isUnattended()) {
                triggerAlarm();
            } else {
                // Owner unplugged while using the phone -> disarm silently.
                stopAlarmAndDisarm();
            }
        }
    };

    // "Unattended" = keyguard locked OR screen off. A swipe-only lock
    // reports isDeviceLocked()==false, and the power-button lock turns
    // the screen off — both must trigger the siren.
    private boolean isUnattended() {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km != null && km.isDeviceLocked()) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && !pm.isInteractive();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        DiagLog.init(this);
        DiagLog.add("SVC created, receivers registering");
        // ACTION_USER_PRESENT is not delivered to manifest receivers on
        // Android 8+, so register it dynamically while the service runs.
        IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(userPresentReceiver, filter,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(userPresentReceiver, filter);
        }
        // Watch the charger directly from the running service (see above).
        IntentFilter powerFilter =
                new IntentFilter(Intent.ACTION_POWER_DISCONNECTED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(powerReceiver, powerFilter,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(powerReceiver, powerFilter);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        DiagLog.add("SVC start: " + action);
        if (ACTION_TRIGGER_ALARM.equals(action)) {
            triggerAlarm();
        } else if (ACTION_TEST_ALARM.equals(action)) {
            startTestSiren();
        } else if (ACTION_STOP.equals(action)) {
            stopAlarmAndDisarm();
        } else {
            // Default / START_MONITOR: foreground monitoring, no sound.
            startForegroundCompat(NOTIF_MONITOR, buildMonitorNotification());
        }
        return START_STICKY;
    }

    private void startForegroundCompat(int id, Notification notification) {
        // Camera type is included only when the CAMERA permission is
        // granted — passing it without the permission throws.
        int type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            type |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(id, notification, type);
        } else {
            startForeground(id, notification);
        }
    }

    /** Start the siren. Idempotent — a second trigger does nothing. */
    private void triggerAlarm() {
        if (alarming) {
            // Already sounding; just make sure the alarm notification is up.
            startForegroundCompat(NOTIF_ALARM, buildAlarmNotification(this));
            return;
        }
        DiagLog.add("ALARM trigger: starting siren");
        alarming = true;
        if (!startSirenAudio()) {
            DiagLog.add("ALARM trigger: siren audio FAILED, disarming");
            alarming = false;
            stopAlarmAndDisarm();
            return;
        }
        startForegroundCompat(NOTIF_ALARM, buildAlarmNotification(this));
        // Front camera takes a photo every 5s in the background (no preview).
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            if (thiefPhotos == null) thiefPhotos = new ThiefPhotos(this);
            thiefPhotos.start();
            DiagLog.add("ALARM trigger: front-camera photos starting (1 per 5s)");
        } else {
            DiagLog.add("ALARM trigger: no camera permission, photos skipped");
        }
        DiagLog.add("ALARM trigger: siren sounding");
        unlockPollHandler.postDelayed(unlockPoll, 2000);
    }

    /** 5-second test siren from the TEST SIREN button. Same audio as the
     * real alarm, but no full-screen alarm screen and it stops itself
     * after 5 seconds without touching the armed state. Tap again to
     * stop it early. */
    private void startTestSiren() {
        if (testMode) {
            stopTestSiren();
            return;
        }
        if (alarming) {
            DiagLog.add("TEST ignored: real alarm is sounding");
            return;
        }
        DiagLog.add("TEST siren start (5s)");
        testMode = true;
        if (!startSirenAudio()) {
            DiagLog.add("TEST siren FAILED to start");
            testMode = false;
            return;
        }
        startForegroundCompat(NOTIF_MONITOR, buildMonitorNotification());
        testHandler.postDelayed(stopTestRunnable, 5000);
    }

    private void stopTestSiren() {
        testHandler.removeCallbacks(stopTestRunnable);
        if (!testMode) return;
        testMode = false;
        stopSirenAudio();
        DiagLog.add("TEST siren stopped");
        boolean armed = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PowerConnectionReceiver.KEY_ARMED, false);
        if (armed) {
            startForegroundCompat(NOTIF_MONITOR, buildMonitorNotification());
        } else {
            stopForeground(true);
            stopSelf();
        }
    }

    /** Wake lock + max alarm volume + looping siren + vibration.
     * Returns false if the audio could not be started. */
    private boolean startSirenAudio() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            // No timeout: the siren must keep sounding until the owner
            // unlocks, even if the alarm screen never came up and the
            // display sleeps. Released in stopSirenAudio().
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "ChargerAlarm::siren");
            wakeLock.acquire();
        }

        // Loud: push the alarm stream to max.
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null) {
            am.setStreamVolume(AudioManager.STREAM_ALARM,
                    am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        }

        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            AssetFileDescriptor afd = getResources().openRawResourceFd(R.raw.siren);
            player.setDataSource(afd.getFileDescriptor(),
                    afd.getStartOffset(), afd.getLength());
            afd.close();
            player.setLooping(true);
            player.prepare();
            player.start();
        } catch (Exception e) {
            DiagLog.add("Siren audio FAILED: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            stopSirenAudio();
            return false;
        }

        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator != null && vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createWaveform(
                    new long[]{0, 600, 400}, 0));
        }
        return true;
    }

    /** Stop the siren sound/vibration/wake lock only. Does not touch the
     * armed flag and does not stop the service. */
    private void stopSirenAudio() {
        if (player != null) {
            try {
                if (player.isPlaying()) player.stop();
            } catch (Exception ignored) {
            }
            player.release();
            player = null;
        }
        if (vibrator != null) {
            vibrator.cancel();
            vibrator = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            wakeLock = null;
        }
    }

    /** Stop the thief photos if they are running (no-op otherwise). */
    private void stopThiefPhotos() {
        if (thiefPhotos != null) {
            thiefPhotos.stop();
            thiefPhotos = null;
        }
    }

    /** Stop the siren, clear notifications, disarm, stop self. */
    private void stopAlarmAndDisarm() {
        DiagLog.add("SVC stopAlarmAndDisarm: alarming was " + alarming);
        alarming = false;
        unlockPollHandler.removeCallbacks(unlockPoll);
        testHandler.removeCallbacks(stopTestRunnable);
        testMode = false;
        stopThiefPhotos();
        stopSirenAudio();
        getSharedPreferences(PowerConnectionReceiver.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(PowerConnectionReceiver.KEY_ARMED, false).apply();
        NotificationManager nm = (NotificationManager)
                getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(NOTIF_ALARM);
            nm.cancel(NOTIF_MONITOR);
        }
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        unlockPollHandler.removeCallbacks(unlockPoll);
        testHandler.removeCallbacks(stopTestRunnable);
        testMode = false;
        stopThiefPhotos();
        try {
            unregisterReceiver(userPresentReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(powerReceiver);
        } catch (Exception ignored) {
        }
        stopSirenAudio();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- Notifications -------------------------------------------------

    private static void ensureChannels(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(
                Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel monitor = new NotificationChannel(
                CHANNEL_MONITOR,
                context.getString(R.string.channel_monitor_name),
                NotificationManager.IMPORTANCE_LOW);
        monitor.setDescription(context.getString(R.string.channel_monitor_desc));
        nm.createNotificationChannel(monitor);
        NotificationChannel alarm = new NotificationChannel(
                CHANNEL_ALARM,
                context.getString(R.string.channel_alarm_name),
                NotificationManager.IMPORTANCE_HIGH);
        alarm.setDescription(context.getString(R.string.channel_alarm_desc));
        nm.createNotificationChannel(alarm);
    }

    private Notification buildMonitorNotification() {
        ensureChannels(this);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_MONITOR)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_armed))
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    /** Full-screen alarm notification. Used by the service and by the
     * receiver as a fallback when the service cannot be started from
     * the background (Android 12+). */
    public static Notification buildAlarmNotification(Context context) {
        ensureChannels(context);
        Intent fullScreen = new Intent(context, AlarmActivity.class);
        fullScreen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        PendingIntent fullScreenPi = PendingIntent.getActivity(context, 0,
                fullScreen,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, CHANNEL_ALARM)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(context.getString(R.string.alarm_title))
                .setContentText(context.getString(R.string.alarm_message,
                        PowerConnectionReceiver.getOwnerName(context)))
                .setCategory(Notification.CATEGORY_ALARM)
                .setPriority(Notification.PRIORITY_MAX)
                .setFullScreenIntent(fullScreenPi, true)
                .setContentIntent(fullScreenPi)
                .setOngoing(true)
                .setAutoCancel(false)
                .build();
    }

    /** Post the alarm notification (full-screen intent). Safe to call
     * from the receiver when the service start was blocked. */
    public static void postAlarmNotification(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(
                Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ALARM, buildAlarmNotification(context));
        }
    }
}
