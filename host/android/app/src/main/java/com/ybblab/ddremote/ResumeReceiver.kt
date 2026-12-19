// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.ybblab.ddremote.access.AccessMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Brings remote back, when the owner left the Home switch on, after the two things that end it without anyone
 * touching the phone:
 *
 * - An update of this app. Whatever way reached the shell before still does (debugging stays on, Shizuku and
 *   root are unchanged), so every way comes back.
 * - A restart. Only the Root way can: root starts the engine on its own, while the other ways need a person to
 *   turn debugging on again first, so they come back when the app is opened.
 *
 * Android allows a foreground service start only for a short while after these broadcasts, and holds back the
 * engine's offer to an app in the background, so the session's service starts first and then waits for the
 * engine, which it starts again itself if this first launch does not get through.
 */
class ResumeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as RemoteApp
        val resume = when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> true
            Intent.ACTION_BOOT_COMPLETED -> app.access.method.value == AccessMethod.ROOT && app.access.root.wasReady
            else -> false
        }
        if (!resume || !app.setupDone || !app.lock.isSet.value || !app.sessions.enabled.value) return
        if (!NotificationGate.ready(app) || RemoteService.state == RemoteService.State.RUNNING) return
        // Tailnet starts from RemoteService once its server has bound the actual bridge port.
        try {
            ContextCompat.startForegroundService(app, Intent(app, RemoteService::class.java).setAction(RemoteService.ACTION_START))
        } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
            return
        }
        RemoteService.state = RemoteService.State.STARTING
        val pending = goAsync()
        app.scope.launch(Dispatchers.IO) {
            try {
                app.sessions.launchEngine()
            } catch (_: Exception) {
                // The service tries again.
            } finally {
                pending.finish()
            }
        }
    }
}
