package com.niranjan.chargeralarm;

import android.content.Context;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Tiny event log shown on the main screen. Every step of the arm /
 * trigger / siren chain writes one line here with a timestamp, so a
 * screenshot of the log shows exactly where the chain breaks instead
 * of guessing.
 *
 * v1.17: the log is now PERSISTED to a file (diaglog.txt in internal
 * storage), not just memory. The old in-memory log was wiped whenever
 * the app process died — which is exactly what happens when an OEM
 * (Xiaomi/Vivo/Oppo/Samsung) kills the background service, so the log
 * screenshot after a failed alarm came back empty and proved nothing.
 * Now the unplug-time entries survive a process kill and a reopen.
 * Call init() once from every entry point (activity, service,
 * receiver) before the first add().
 */
public class DiagLog {
    private static final int MAX = 60;
    private static final String FILE_NAME = "diaglog.txt";
    private static final List<String> ENTRIES = new ArrayList<>();
    private static File logFile = null;
    private static boolean loaded = false;

    /** Point the log at the on-disk file and reload its tail. Safe to
     * call repeatedly; reloads only when the file path changes or on
     * first use in this process. */
    public static synchronized void init(Context context) {
        if (context == null) return;
        try {
            File f = new File(context.getFilesDir(), FILE_NAME);
            if (logFile == null || !logFile.equals(f)) {
                logFile = f;
                loaded = false;
            }
            if (!loaded) {
                loaded = true;
                ENTRIES.clear();
                if (f.exists()) {
                    List<String> tail = new ArrayList<>();
                    BufferedReader r = new BufferedReader(new FileReader(f));
                    String line;
                    while ((line = r.readLine()) != null) {
                        tail.add(line);
                        while (tail.size() > MAX) tail.remove(0);
                    }
                    r.close();
                    ENTRIES.addAll(tail);
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static synchronized void add(String msg) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = t + " " + msg;
        ENTRIES.add(line);
        while (ENTRIES.size() > MAX) ENTRIES.remove(0);
        if (logFile != null) {
            try {
                FileOutputStream out = new FileOutputStream(logFile, true);
                out.write((line + "\n").getBytes("UTF-8"));
                out.close();
                // Keep the file bounded: rewrite with the last MAX lines.
                if (logFile.length() > 65536) {
                    FileOutputStream rewrite =
                            new FileOutputStream(logFile, false);
                    for (String e : ENTRIES) {
                        rewrite.write((e + "\n").getBytes("UTF-8"));
                    }
                    rewrite.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    public static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (String e : ENTRIES) sb.append(e).append("\n");
        return sb.toString();
    }
}
