// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps a no-credential host unlocked while a controller session is connected.
 *
 * The host only calls this after KeyguardManager.isDeviceSecure() reported false. The sequence is
 * deliberately simple and fire-and-forget: wake the display, dismiss the swipe keyguard with the
 * platform shell tools, disable the keyguard for the lifetime of the session, then turn the panel
 * back off. Restoring the original keyguard setting and turning the panel off on disconnect leaves
 * the device locked again, without any periodic wake-ups that would make the screen blink.
 */
final class SessionPower {
    private static final String TAG = "DDRemotePower";
    private static final Pattern SIZE_PATTERN = Pattern.compile("(?:Override|Physical) size:\\s*(\\d+)x(\\d+)");
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "dd-session-power");
        thread.setDaemon(true);
        return thread;
    });

    private static boolean lockChanged;
    private static boolean lockOriginallyDisabled;

    private SessionPower() {}

    /** Queue the connect-time wake/unlock/off sequence; returns immediately so Binder stays responsive. */
    static boolean unlockAndSleep(boolean wakeAndSleep) {
        try {
            WORKER.execute(() -> {
                try {
                    unlockAndSleepBlocking(wakeAndSleep);
                } catch (Throwable error) {
                    Log.w(TAG, "session unlock failed", error);
                }
            });
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "session unlock queue failed", error);
            return false;
        }
    }

    /**
     * Restore the keyguard setting and turn the screen off, waiting for the shell sequence to
     * finish so the engine can be stopped right after this acknowledged restore.
     */
    static boolean restoreAndLock() {
        CountDownLatch finished = new CountDownLatch(1);
        try {
            WORKER.execute(() -> {
                try {
                    restoreAndLockBlocking();
                } catch (Throwable error) {
                    Log.w(TAG, "session lock failed", error);
                } finally {
                    finished.countDown();
                }
            });
            // The worker may still be finishing an earlier unlock sequence; wait for both.
            finished.await(8, TimeUnit.SECONDS);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "session lock queue failed", error);
            return false;
        }
    }

    private static void unlockAndSleepBlocking(boolean wakeAndSleep) {
        disableKeyguardForSession();
        if (!wakeAndSleep) return;

        if (!isAwake()) {
            runShell(1500, "/system/bin/input", "keyevent", "224"); // KEYCODE_WAKEUP
            sleep(450);
        }
        dismissKeyguard();
        sleepDisplay();
    }

    private static void restoreAndLockBlocking() {
        String current = execRead(1500, "/system/bin/locksettings", "get-disabled");
        boolean currentlyDisabled = current.toLowerCase().contains("true");
        // Also restore when a previous engine process was restarted mid-session and lost its
        // in-memory flag, so a crash cannot leave the lock screen disabled indefinitely.
        if (lockChanged || (currentlyDisabled && !lockOriginallyDisabled)) {
            int code = runShell(1500, "/system/bin/locksettings", "set-disabled", "false");
            if (code == 0) {
                lockChanged = false;
                lockOriginallyDisabled = false;
            } else {
                Log.w(TAG, "could not restore keyguard setting, exit=" + code);
            }
        }
        sleepDisplay();
    }

    private static void disableKeyguardForSession() {
        if (lockChanged || lockOriginallyDisabled) return;
        String state = execRead(1500, "/system/bin/locksettings", "get-disabled");
        if (state.toLowerCase().contains("true")) {
            lockOriginallyDisabled = true;
            return;
        }
        int code = runShell(1500, "/system/bin/locksettings", "set-disabled", "true");
        if (code == 0) {
            lockChanged = true;
        } else {
            Log.w(TAG, "locksettings set-disabled failed, exit=" + code);
        }
    }

    private static void dismissKeyguard() {
        int code = runShell(1500, "/system/bin/wm", "dismiss-keyguard");
        sleep(250);
        if (code == 0 && !keyguardShowing()) return;

        // Fallback for OEM keyguards where `wm dismiss-keyguard` is a no-op: MENU often dismisses
        // a non-secure swipe lock, and a short upward swipe covers the remaining gesture-only UI.
        runShell(1500, "/system/bin/input", "keyevent", "82"); // KEYCODE_MENU
        sleep(180);
        if (code != 0 || keyguardShowing()) {
            swipeUpToUnlock();
            sleep(250);
        }
    }

    private static void swipeUpToUnlock() {
        int width = 1080;
        int height = 2400;
        String size = execRead(1200, "/system/bin/wm", "size");
        Matcher matcher = SIZE_PATTERN.matcher(size);
        while (matcher.find()) {
            try {
                width = Integer.parseInt(matcher.group(1));
                height = Integer.parseInt(matcher.group(2));
            } catch (NumberFormatException ignored) {}
        }
        if (width < 100 || height < 100) return;
        int x = width / 2;
        int fromY = Math.round(height * 0.82f);
        int toY = Math.round(height * 0.22f);
        runShell(1800, "/system/bin/input", "swipe",
                String.valueOf(x), String.valueOf(fromY),
                String.valueOf(x), String.valueOf(toY), "180");
    }

    private static void sleepDisplay() {
        if (!isAwake()) return;
        runShell(1500, "/system/bin/input", "keyevent", "223"); // KEYCODE_SLEEP
        sleep(250);
        if (isAwake()) {
            runShell(1500, "/system/bin/input", "keyevent", "26"); // KEYCODE_POWER
            sleep(250);
        }
    }

    private static boolean isAwake() {
        String dump = execRead(1500, "/system/bin/dumpsys", "power");
        if (dump.isEmpty()) return false;
        if (dump.contains("mWakefulness=Awake") || dump.contains("mWakefulness=FullyAwake")
                || dump.contains("Display Power: state=ON")) {
            return true;
        }
        return !dump.contains("mWakefulness=Asleep") && !dump.contains("mWakefulness=Dozing")
                && !dump.contains("mWakefulness=Dreaming") && dump.contains("state=ON");
    }

    private static boolean keyguardShowing() {
        String dump = execRead(1500, "/system/bin/dumpsys", "window");
        if (dump.isEmpty()) return false;
        return dump.contains("mDreamingLockscreen=true")
                || dump.contains("mShowingLockscreen=true")
                || dump.contains("mKeyguardShowing=true")
                || dump.contains("keyguardShowing=true")
                || dump.contains("isStatusBarKeyguard=true");
    }

    private static int runShell(long timeoutMs, String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return -1;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                StringBuilder output = new StringBuilder();
                while ((line = reader.readLine()) != null) {
                    if (output.length() < 4096) output.append(line).append('\n');
                }
                if (process.exitValue() != 0) {
                    Log.w(TAG, String.join(" ", command) + " exit=" + process.exitValue()
                            + " " + output.toString().trim());
                }
            }
            return process.exitValue();
        } catch (Throwable error) {
            Log.w(TAG, "shell command failed: " + String.join(" ", command), error);
            return -1;
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static String execRead(long timeoutMs, String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder output = new StringBuilder();
            // Some dumps are larger than a pipe buffer, so drain stdout while waiting.
            final Process child = process;
            final StringBuilder sink = output;
            Thread reader = new Thread(() -> {
                try (BufferedReader input = new BufferedReader(
                        new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = input.readLine()) != null) {
                        if (sink.length() < 131072) sink.append(line).append('\n');
                    }
                } catch (Throwable ignored) {}
            }, "dd-power-reader");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return "";
            }
            reader.join(250);
            return output.toString();
        } catch (Throwable error) {
            Log.w(TAG, "shell read failed: " + String.join(" ", command), error);
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}