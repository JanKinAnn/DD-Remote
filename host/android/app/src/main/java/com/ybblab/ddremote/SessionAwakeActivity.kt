// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import java.lang.ref.WeakReference

/**
 * A zero-brightness black screen kept over the keyguard while a controller is connected and the
 * physical display is off. It keeps the system interactive and the app in the foreground, so
 * Android 14+ does not suspend Wi-Fi or turn the high-performance lock into an inactive low-latency
 * lock while the screen is off. It never asks for, enters, or bypasses the device lock credential:
 * touching it simply finishes this activity and reveals the normal lock screen or home screen.
 */
class SessionAwakeActivity : Activity() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val releaseWakeLock = Runnable {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!RemoteService.isSessionAwakeWanted()) {
            finish()
            return
        }
        active = WeakReference(this)
        applyWindow()
        val cover = View(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            setOnClickListener {
                // The owner touched the screen: return to the regular display immediately.
                finish()
            }
        }
        setContentView(cover)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (!RemoteService.isSessionAwakeWanted()) {
            finish()
            return
        }
        applyWindow()
        wakeIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        if (!RemoteService.isSessionAwakeWanted()) {
            finish()
            return
        }
        applyWindow()
        wakeIfNeeded()
    }

    private fun applyWindow() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        )
        window.attributes = window.attributes.apply { screenBrightness = 0f }
    }

    private fun wakeIfNeeded() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isInteractive) return
        @Suppress("DEPRECATION")
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "DDRemote:SessionAwakeWake",
        )
        lock.setReferenceCounted(false)
        runCatching { lock.acquire(1500L) }
        handler.removeCallbacks(releaseWakeLock)
        handler.postDelayed(releaseWakeLock, 1600L)
        wakeLock = lock
    }

    override fun onDestroy() {
        handler.removeCallbacks(releaseWakeLock)
        releaseWakeLock.run()
        if (active?.get() === this) active = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var active: WeakReference<SessionAwakeActivity>? = null

        fun finishActive() {
            val activity = active?.get() ?: return
            activity.runOnUiThread {
                if (!activity.isFinishing) activity.finish()
            }
        }
    }
}
