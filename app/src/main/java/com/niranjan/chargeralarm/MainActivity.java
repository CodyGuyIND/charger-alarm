package com.niranjan.chargeralarm;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int REQ_NOTIFICATIONS = 1;

    private TextView statusText;
    private TextView chargerInfoText;
    private TextView ownerNameText;
    private TextView notifWarnText;
    private TextView batteryWarnText;
    private TextView logText;
    private Button toggleButton;
    private Button testButton;
    private Button changeNameButton;
    private Boolean lastPluggedLogged = null;

    // Live battery updates: without this the screen only refreshes when
    // the activity is paused/resumed, so plugging in the charger while
    // the app is open showed nothing for seconds (seen in the user's
    // screen recording). ACTION_BATTERY_CHANGED is sticky, so registering
    // also delivers the current state immediately.
    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            boolean plugged = isPluggedIn();
            if (lastPluggedLogged == null || lastPluggedLogged != plugged) {
                DiagLog.add("UI battery: plugged=" + plugged
                        + " " + chargerInfo());
                lastPluggedLogged = plugged;
            }
            refreshStatus();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagLog.init(this);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.status_text);
        chargerInfoText = findViewById(R.id.charger_info_text);
        ownerNameText = findViewById(R.id.owner_name_text);
        notifWarnText = findViewById(R.id.notif_warn_text);
        batteryWarnText = findViewById(R.id.battery_warn_text);
        logText = findViewById(R.id.log_text);
        toggleButton = findViewById(R.id.toggle_button);
        testButton = findViewById(R.id.test_button);
        changeNameButton = findViewById(R.id.change_name_button);

        toggleButton.setOnClickListener(v -> onToggleClicked());
        testButton.setOnClickListener(v -> onTestClicked());
        changeNameButton.setOnClickListener(v -> showOwnerNameDialog());

        boolean notifGranted = true;
        if (Build.VERSION.SDK_INT >= 33) {
            notifGranted = checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        boolean cameraGranted = checkSelfPermission(
                android.Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        DiagLog.add("UI opened: " + Build.MANUFACTURER + " " + Build.MODEL
                + " SDK " + Build.VERSION.SDK_INT
                + " notifPerm=" + notifGranted
                + " cameraPerm=" + cameraGranted);

        // POST_NOTIFICATIONS is a runtime permission on Android 13+.
        // Without it the "Alarm armed" notification (and the full-screen
        // alarm notification) cannot be shown.
        // CAMERA is needed for the front-camera thief video that records
        // in the background while the alarm sounds — it must be granted
        // BEFORE the alarm triggers, because the phone is locked then
        // and no permission dialog can be shown.
        java.util.ArrayList<String> perms = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (!notifGranted) {
                perms.add(android.Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (!cameraGranted) {
            perms.add(android.Manifest.permission.CAMERA);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), REQ_NOTIFICATIONS);
        }

        // Battery optimization: the #1 reason the alarm "stops working"
        // on a friend's phone is the OEM (Xiaomi/Vivo/Oppo/Samsung)
        // killing the monitor service in the background, or Doze
        // delaying the unplug broadcast. Ask once to exempt the app;
        // until exempt, a warning stays visible under the status.
        SharedPreferences earlyPrefs = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        if (!isBatteryOptExempt()
                && !earlyPrefs.getBoolean("battery_opt_asked", false)) {
            earlyPrefs.edit().putBoolean("battery_opt_asked", true).apply();
            showBatteryOptDialog();
        }

        // Owner name: asked once on first launch, shown on the alarm
        // screen ("...साइरेन बंद करने के लिये <name> को बुलाओ").
        SharedPreferences prefs = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        if (!prefs.contains(PowerConnectionReceiver.KEY_OWNER_NAME)) {
            showOwnerNameDialog();
        }
    }

    /** True when Android is told not to optimise (kill) this app. */
    private boolean isBatteryOptExempt() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    /** One-time prompt: open the system battery-optimization screen
     * for this app so the monitor service is not killed in the
     * background. The user still has to tap "Allow" / "Don't
     * optimize" there — the app cannot grant it itself. */
    private void showBatteryOptDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.battery_opt_title)
                .setMessage(R.string.battery_opt_message)
                .setCancelable(false)
                .setPositiveButton(R.string.battery_opt_open, (dialog, which) -> {
                    try {
                        Intent intent = new Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    } catch (Exception e) {
                        DiagLog.add("UI battery-opt settings FAILED "
                                + e.getClass().getSimpleName());
                    }
                })
                .setNegativeButton(R.string.battery_opt_later, null)
                .show();
    }

    /** First-run (or "नाम बदलें") name dialog. Cannot be dismissed
     * empty — without a name the alarm screen would show "मालिक". */
    private void showOwnerNameDialog() {
        SharedPreferences prefs = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        String current = prefs.getString(
                PowerConnectionReceiver.KEY_OWNER_NAME, "");
        final EditText input = new EditText(this);
        input.setText(current);
        input.setHint(R.string.owner_name_hint);
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle(R.string.owner_name_title)
                .setMessage(R.string.owner_name_message)
                .setView(input)
                .setCancelable(false)
                .setPositiveButton(R.string.save, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        Toast.makeText(this, R.string.owner_name_empty,
                                Toast.LENGTH_SHORT).show();
                        showOwnerNameDialog();
                        return;
                    }
                    prefs.edit().putString(
                            PowerConnectionReceiver.KEY_OWNER_NAME, name).apply();
                    DiagLog.add("UI owner name saved: " + name);
                    refreshStatus();
                })
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Live updates while the app is open (see batteryReceiver).
        IntentFilter batteryFilter =
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(batteryReceiver, batteryFilter,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(batteryReceiver, batteryFilter);
        }
        // Auto-arm if the charger is already connected. POWER_CONNECTED only
        // fires on the plug-in moment, so an app installed/opened while the
        // phone is already charging would otherwise sit Disarmed forever.
        assertArmedWhileCharging();
        refreshStatus();
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(batteryReceiver);
        } catch (Exception ignored) {
        }
        super.onPause();
    }

    // If the charger is connected and the alarm is not armed yet, arm it
    // now (same path as the manual ARM button). Called on every resume AND
    // inside refreshStatus(), so a missed POWER_CONNECTED broadcast or a
    // stray disarm can never leave the screen showing "not armed" while
    // the charger is connected.
    private void assertArmedWhileCharging() {
        SharedPreferences prefs = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        if (prefs.getBoolean(PowerConnectionReceiver.KEY_ARMED, false)) return;
        if (!isPluggedIn()) {
            DiagLog.add("UI auto-arm: skipped, not plugged");
            return;
        }
        prefs.edit().putBoolean(PowerConnectionReceiver.KEY_ARMED, true).apply();
        Intent svc = new Intent(this, AlarmService.class);
        svc.setAction(AlarmService.ACTION_START_MONITOR);
        try {
            startForegroundService(svc);
            DiagLog.add("UI auto-arm: armed=true, service start OK");
        } catch (Exception e) {
            DiagLog.add("UI auto-arm: armed=true, service start FAILED "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            // Service start failed; the armed flag is set, status will show
            // Armed and the next resume retries the service start.
        }
    }

    private void onTestClicked() {
        DiagLog.add("UI TEST SIREN button tapped");
        Intent svc = new Intent(this, AlarmService.class);
        svc.setAction(AlarmService.ACTION_TEST_ALARM);
        try {
            startForegroundService(svc);
        } catch (Exception e) {
            DiagLog.add("UI TEST start FAILED "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            Toast.makeText(this, R.string.service_start_failed,
                    Toast.LENGTH_LONG).show();
        }
        refreshStatus();
    }

    private void onToggleClicked() {
        SharedPreferences prefs = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        boolean armed = prefs.getBoolean(PowerConnectionReceiver.KEY_ARMED, false);
        if (armed) {
            // Manual disarm.
            prefs.edit().putBoolean(PowerConnectionReceiver.KEY_ARMED, false).apply();
            stopService(new Intent(this, AlarmService.class));
            Toast.makeText(this, R.string.disarmed, Toast.LENGTH_SHORT).show();
        } else {
            if (!isPluggedIn()) {
                Toast.makeText(this, R.string.plug_in_first, Toast.LENGTH_LONG).show();
                return;
            }
            prefs.edit().putBoolean(PowerConnectionReceiver.KEY_ARMED, true).apply();
            Intent svc = new Intent(this, AlarmService.class);
            svc.setAction(AlarmService.ACTION_START_MONITOR);
            try {
                startForegroundService(svc);
            } catch (Exception e) {
                // Should not happen from a foreground activity, but never crash.
                Toast.makeText(this, R.string.service_start_failed,
                        Toast.LENGTH_LONG).show();
            }
            Toast.makeText(this, R.string.armed, Toast.LENGTH_SHORT).show();
        }
        refreshStatus();
    }

    // Is a charger PLUGGED IN — not "is current flowing". This is the fix
    // for fast chargers (e.g. 80W): BatteryManager.isCharging() reports
    // whether current is flowing into the battery, and a fast charger
    // pauses/resumes current for heat and battery care, so isCharging()
    // can read false while the cable is still connected. The sticky
    // ACTION_BATTERY_CHANGED intent's EXTRA_PLUGGED is the ground truth
    // for "cable connected" — the same source the status bar uses.
    // isCharging() is kept only as a fallback if the sticky intent is null.
    private boolean isPluggedIn() {
        Intent battery = getBatteryIntent();
        if (battery != null) {
            int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            if (plugged != 0) return true;
        }
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        return bm != null && bm.isCharging();
    }

    private Intent getBatteryIntent() {
        // null receiver -> returns the last sticky ACTION_BATTERY_CHANGED.
        return registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    }

    // Small diagnostic line so the user (and we) can see exactly what the
    // app detects: charger type + battery level.
    private String chargerInfo() {
        Intent battery = getBatteryIntent();
        if (battery == null) return "Charger: unknown";
        int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int pct = level >= 0 ? (level * 100 / scale) : -1;
        String type;
        if (plugged == BatteryManager.BATTERY_PLUGGED_AC) {
            type = "connected (AC)";
        } else if (plugged == BatteryManager.BATTERY_PLUGGED_USB) {
            type = "connected (USB)";
        } else if (plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS) {
            type = "connected (wireless)";
        } else {
            type = "not connected";
        }
        return "Charger: " + type + (pct >= 0 ? " • " + pct + "%" : "");
    }

    private void refreshStatus() {
        // Self-healing: while the charger is connected the alarm must be
        // armed — re-assert before displaying, so the screen can never
        // show "not armed" with the charger plugged in.
        assertArmedWhileCharging();
        // Warn if notifications are off: on Android 13+ the siren's
        // full-screen alarm is posted as a notification, so a denied
        // permission can silently kill the whole alarm path.
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            notifWarnText.setText(R.string.notif_warn);
            notifWarnText.setVisibility(android.view.View.VISIBLE);
        } else {
            notifWarnText.setVisibility(android.view.View.GONE);
        }
        // Battery-optimization warning: stays until the app is exempt,
        // because a killed monitor service means no alarm at all.
        if (!isBatteryOptExempt()) {
            batteryWarnText.setText(R.string.battery_warn);
            batteryWarnText.setVisibility(android.view.View.VISIBLE);
        } else {
            batteryWarnText.setVisibility(android.view.View.GONE);
        }
        SharedPreferences prefs = getSharedPreferences(
                PowerConnectionReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        boolean armed = prefs.getBoolean(PowerConnectionReceiver.KEY_ARMED, false);
        boolean charging = isPluggedIn();
        chargerInfoText.setText(chargerInfo());
        ownerNameText.setText(getString(R.string.owner_label,
                PowerConnectionReceiver.getOwnerName(this)));
        if (armed && charging) {
            statusText.setText(R.string.status_armed_charging);
            toggleButton.setText(R.string.disarm);
        } else if (armed) {
            statusText.setText(R.string.status_armed);
            toggleButton.setText(R.string.disarm);
        } else {
            if (charging) {
                statusText.setText(R.string.status_charging);
                toggleButton.setText(R.string.arm);
            } else {
                statusText.setText(R.string.status_disarmed);
                toggleButton.setText(R.string.arm);
            }
        }
        logText.setText(DiagLog.dump());
    }
}
