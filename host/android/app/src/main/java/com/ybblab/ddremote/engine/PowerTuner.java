// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.os.Build;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Best-effort background power allowances for the host package. Runs as the shell user (uid 2000)
 * from the engine process. Every command is optional and failures are ignored.
 */
final class PowerTuner {
    private static final String TAG = "DDRemotePowerTuner";

    private PowerTuner() {
    }

    static void tuneAsync(String packageName) {
        Thread thread = new Thread(() -> {
            try {
                tune(packageName);
            } catch (Throwable t) {
                android.util.Log.d(TAG, "power tuning skipped", t);
            }
        }, "remote-power-tune");
        thread.setDaemon(true);
        thread.start();
    }

    private static void tune(String packageName) {
        exec(1500, "/system/bin/dumpsys", "deviceidle", "whitelist", "+" + packageName);
        exec(1500, "/system/bin/am", "set-standby-bucket", packageName, "active");
        exec(1500, "/system/bin/appops", "set", packageName, "RUN_ANY_IN_BACKGROUND", "allow");
        exec(1500, "/system/bin/appops", "set", packageName, "WAKE_LOCK", "allow");
        if (isXiaomi()) {
            appendListSetting("cloud_lowlatency_whitelist", packageName);
            appendListSetting("cloud_network_priority_whitelist", packageName);
            appendListSetting("cloud_memory_freeze_whitelist", packageName);
        }
    }

    private static boolean isXiaomi() {
        String manufacturer = String.valueOf(Build.MANUFACTURER).toLowerCase();
        String brand = String.valueOf(Build.BRAND).toLowerCase();
        if (manufacturer.contains("xiaomi") || brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")) {
            return true;
        }
        String miui = execRead(1500, "/system/bin/getprop", "ro.miui.ui.version.name");
        return miui != null && !miui.isEmpty() && !"null".equals(miui);
    }

    private static void appendListSetting(String key, String packageName) {
        String current = readSetting(key);
        if (current == null || current.isEmpty() || "null".equals(current)) {
            exec(1500, "/system/bin/settings", "put", "system", key, packageName);
            return;
        }
        for (String part : current.split("[,:\\s]+")) {
            if (packageName.equals(part.trim())) return;
        }
        exec(1500, "/system/bin/settings", "put", "system", key, current.trim() + "," + packageName);
    }

    private static String readSetting(String key) {
        return execRead(1500, "/system/bin/settings", "get", "system", key);
    }

    private static String execRead(long timeoutMs, String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null;
            }
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) output.append(line).append('\n');
            }
            return output.toString().trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static boolean exec(long timeoutMs, String... command) {
        return execRead(timeoutMs, command) != null;
    }
}
