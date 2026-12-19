package com.niranjan.chargeralarm;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;

/**
 * Manifest receiver for the power / boot broadcasts.
 *
 * NOTE on ACTION_USER_PRESENT: on Android 8+ it is NOT delivered to
 * manifest-declared receivers (it is not on the implicit-broadcast
 * exemption list), so it is deliberately NOT handled here at all. The
 * service registers it dynamically while it runs, and only stops the
 * siren when it is actually sounding — an unlock must never disarm a
 * merely armed alarm. (An earlier version disarmed on USER_PRESENT in
 * this receiver; a late/batched unlock broadcast kept flipping a
 * freshly armed alarm back to Disarmed.)
 *
 * NOTE on starting the foreground service from this receiver: on
 * Android 12+ a background start can throw
 * ForegroundServiceStartNotAllowedException, so every start is wrapped
 * in try/catch and the alarm path additionally posts a high-priority
 * full-screen-intent notification, which is the sanctioned way to bring
 * up AlarmActivity from the background. AlarmActivity then starts the
 * service from a foreground (visible) context, which is always allowed.
 */
public class PowerConnectionReceiver extends BroadcastReceiver {

    public static final String PREFS_NAME = "charger_alarm";
    public static final String KEY_ARMED = "armed";
    public static final String KEY_OWNER_NAME = "owner_name";

    /** Owner's name for the alarm screen; "the owner" if not set yet. */
    public static String getOwnerName(Context context) {
        String name = context.getSharedPreferences(PREFS_NAME,
                Context.MODE_PRIVATE).getString(KEY_OWNER_NAME, "");
        return (name == null || name.trim().isEmpty())
                ? "the owner" : name.trim();
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        DiagLog.init(context);
        String action = intent.getAction();
        SharedPreferences prefs = context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE);
        DiagLog.add("RX " + action);

        if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
            // Charger plugged in -> arm automatically.
            prefs.edit().putBoolean(KEY_ARMED, true).apply();
            DiagLog.add("RX CONNECT: armed=true");
            Intent svc = new Intent(context, AlarmService.class);
            svc.setAction(AlarmService.ACTION_START_MONITOR);
            try {
                context.startForegroundService(svc);
                DiagLog.add("RX CONNECT: service start OK");
            } catch (Exception e) {
                DiagLog.add("RX CONNECT: service start FAILED "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                // Android 12+ background-start restriction; the monitoring
                // service is (re)started from MainActivity when opened, and
                // the disconnect path below does not depend on it.
            }
        } else if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
            boolean armed = prefs.getBoolean(KEY_ARMED, false);
            if (!armed) {
                DiagLog.add("RX UNPLUG: not armed, ignoring");
                return;
            }

            KeyguardManager km = (KeyguardManager) context.getSystemService(
                    Context.KEYGUARD_SERVICE);
            boolean locked = km != null && km.isDeviceLocked();
            // "Locked" = keyguard locked OR screen off. Two gaps the old
            // check missed: (1) a swipe-only lock screen reports
            // isDeviceLocked()==false, so unplugging silently disarmed;
            // (2) the user locks the phone with the power button, which
            // turns the screen off — screen off means the owner is not
            // actively using the phone, so the siren must fire.
            PowerManager pm = (PowerManager) context.getSystemService(
                    Context.POWER_SERVICE);
            boolean screenOff = pm != null && !pm.isInteractive();
            boolean unattended = locked || screenOff;
            DiagLog.add("RX UNPLUG: armed, locked=" + locked
                    + " screenOff=" + screenOff);

            if (unattended) {
                // Someone unplugged the charger while the phone is locked:
                // trigger the alarm. Try the service first, and always post
                // the full-screen notification so AlarmActivity comes up.
                Intent svc = new Intent(context, AlarmService.class);
                svc.setAction(AlarmService.ACTION_TRIGGER_ALARM);
                try {
                    context.startForegroundService(svc);
                    DiagLog.add("RX UNPLUG: alarm service start OK");
                } catch (Exception e) {
                    DiagLog.add("RX UNPLUG: alarm service start FAILED "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                    // Fallback is the full-screen notification below — but
                    // on Android 13+ it is silently dropped if the
                    // notification permission was denied, so record that
                    // here: it is the difference between "alarm screen
                    // never appeared" and "service start blocked".
                    if (Build.VERSION.SDK_INT >= 33
                            && context.checkSelfPermission(
                                    Manifest.permission.POST_NOTIFICATIONS)
                                    != PackageManager.PERMISSION_GRANTED) {
                        DiagLog.add("RX UNPLUG: WARNING notifications "
                                + "denied, alarm notification will be dropped");
                    }
                }
                AlarmService.postAlarmNotification(context);
                DiagLog.add("RX UNPLUG: alarm notification posted");
            } else {
                // Owner unplugged while unlocked -> disarm silently.
                DiagLog.add("RX UNPLUG: owner (unlocked), disarming");
                prefs.edit().putBoolean(KEY_ARMED, false).apply();
                context.stopService(new Intent(context, AlarmService.class));
            }
        } else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            // App was just updated: the update kills the monitor service,
            // so the alarm LOOKS armed (flag is saved) but nothing is
            // listening for the unplug — that is why it "stops working"
            // right after installing a new version. Restart the monitor
            // if it was armed and the charger is connected.
            DiagLog.add("RX REPLACED: armed was "
                    + prefs.getBoolean(KEY_ARMED, false));
            if (prefs.getBoolean(KEY_ARMED, false) && isPluggedIn(context)) {
                Intent svc = new Intent(context, AlarmService.class);
                svc.setAction(AlarmService.ACTION_START_MONITOR);
                try {
                    context.startForegroundService(svc);
                    DiagLog.add("RX REPLACED: monitor restarted");
                } catch (Exception e) {
                    DiagLog.add("RX REPLACED: service start FAILED "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        } else if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            DiagLog.add("RX BOOT: armed was "
                    + prefs.getBoolean(KEY_ARMED, false));
            boolean armed = prefs.getBoolean(KEY_ARMED, false);
            if (armed) {
                if (isPluggedIn(context)) {
                    Intent svc = new Intent(context, AlarmService.class);
                    svc.setAction(AlarmService.ACTION_START_MONITOR);
                    try {
                        context.startForegroundService(svc);
                    } catch (Exception ignored) {
                    }
                } else {
                    // Was armed but no charger after reboot -> disarm.
                    prefs.edit().putBoolean(KEY_ARMED, false).apply();
                }
            }
        }
    }

    // Same plugged-in check as MainActivity: EXTRA_PLUGGED from the sticky
    // battery intent (cable connected), not isCharging() (current flowing).
    // Fast chargers pause current for heat/battery care, so isCharging()
    // can read false while the cable is still in.
    private static boolean isPluggedIn(Context context) {
        Intent battery = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            return battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        }
        BatteryManager bm = (BatteryManager) context.getSystemService(
                Context.BATTERY_SERVICE);
        return bm != null && bm.isCharging();
    }
}
