package com.niranjan.chargeralarm;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * Full-screen alarm screen shown over the lock screen.
 *
 * There is deliberately NO stop button: the siren stops ONLY when the
 * device is unlocked (ACTION_USER_PRESENT), which the service and this
 * activity both listen for. While this screen is in front, the volume
 * keys are swallowed so the siren cannot be silenced with the buttons.
 */
public class AlarmActivity extends Activity {

    private TextView titleText;
    private TextView messageText;
    private boolean secondMessageShown = false;

    // Siren flash: the heading blinks red/blue like a police light.
    private static final int FLASH_RED = 0xFFFF0000;
    private static final int FLASH_BLUE = 0xFF3399FF;
    private static final int FLASH_MS = 350;
    private boolean flashRed = true;
    private final Handler flashHandler = new Handler(Looper.getMainLooper());
    private final Runnable flashRunnable = new Runnable() {
        @Override
        public void run() {
            if (titleText != null) {
                titleText.setTextColor(flashRed ? FLASH_RED : FLASH_BLUE);
                flashRed = !flashRed;
            }
            flashHandler.postDelayed(this, FLASH_MS);
        }
    };

    // Unlock poll: same reason as the service's poll — the USER_PRESENT
    // broadcast can be delayed or never delivered (Vivo restrictions,
    // trust-agent unlocks), so check the lock state directly every 2s
    // and close this screen once the phone is really unlocked.
    private final Handler unlockPollHandler = new Handler(Looper.getMainLooper());
    private final Runnable unlockPoll = new Runnable() {
        @Override
        public void run() {
            if (checkUnlocked()) return;
            unlockPollHandler.postDelayed(this, 2000);
        }
    };

    /** True if the phone is unlocked and in use: stop the siren and
     * close this screen. Only when a secure lock exists (otherwise
     * there is no keyguard to dismiss and this would fire at once). */
    private boolean checkUnlocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (km != null && km.isDeviceSecure() && !km.isKeyguardLocked()
                && pm != null && pm.isInteractive()) {
            DiagLog.add("ALARM poll: unlocked, stopping service");
            stopService(new Intent(this, AlarmService.class));
            finish();
            return true;
        }
        return false;
    }

    private final BroadcastReceiver userPresentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                // Device unlocked -> the siren must stop. Tell the service
                // directly as well as finishing: the service has its own
                // USER_PRESENT receiver, but if that one ever misses the
                // broadcast (seen in the field: unlock did not stop the
                // siren), this is the backup that stops it. Stopping the
                // service releases the siren player (same as manual DISARM,
                // which is proven to stop it).
                DiagLog.add("ALARM unlock seen, stopping service");
                context.stopService(new Intent(context, AlarmService.class));
                finish();
            }
        }
    };

    // If the thief plugs the charger back in while the alarm is sounding,
    // the siren does NOT stop — instead the screen shows the "too late"
    // message. The siren still stops only on unlock.
    private final BroadcastReceiver replugReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_POWER_CONNECTED.equals(intent.getAction())) {
                if (!secondMessageShown && messageText != null) {
                    secondMessageShown = true;
                    messageText.setText(R.string.alarm_replug_message);
                    DiagLog.add("ALARM: charger plugged back in, second message shown");
                }
            }
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        // Safety net for a missed USER_PRESENT: if this screen becomes
        // visible and the keyguard is already gone, the user has unlocked.
        checkUnlocked();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagLog.init(this);

        // Show over the lock screen and turn the screen on. We do NOT
        // dismiss the keyguard: only a real unlock stops the alarm.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        setContentView(R.layout.activity_alarm);
        titleText = findViewById(R.id.alarm_title_text);
        messageText = findViewById(R.id.alarm_message_text);
        // Sub-heading with the owner's name (set on first app launch).
        messageText.setText(getString(R.string.alarm_message,
                PowerConnectionReceiver.getOwnerName(this)));
        // Heading flashes red/blue like a siren.
        flashHandler.post(flashRunnable);

        // We are now a visible foreground activity, so starting the
        // foreground service is always allowed here (even if the
        // receiver's background start was blocked on Android 12+).
        Intent svc = new Intent(this, AlarmService.class);
        svc.setAction(AlarmService.ACTION_TRIGGER_ALARM);
        try {
            startForegroundService(svc);
        } catch (Exception ignored) {
        }

        IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(userPresentReceiver, filter,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(userPresentReceiver, filter);
        }

        // Watch for the charger being plugged back in while sounding.
        IntentFilter replugFilter =
                new IntentFilter(Intent.ACTION_POWER_CONNECTED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(replugReceiver, replugFilter,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(replugReceiver, replugFilter);
        }

        unlockPollHandler.postDelayed(unlockPoll, 2000);
    }

    @Override
    protected void onDestroy() {
        flashHandler.removeCallbacks(flashRunnable);
        unlockPollHandler.removeCallbacks(unlockPoll);
        try {
            unregisterReceiver(userPresentReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(replugReceiver);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    // ---- Volume keys must do NOTHING while the alarm is sounding. ----
    // Key events reach the focused activity first; returning true here
    // consumes them before the system can change the volume.

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        // No way out of this screen except unlocking the phone.
    }
}
