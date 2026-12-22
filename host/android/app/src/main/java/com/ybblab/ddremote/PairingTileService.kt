// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.ybblab.ddremote.adb.AirModePairingManager.PairingInput
import com.ybblab.ddremote.adb.AirModePairingManager.PairingState
import com.ybblab.ddremote.adb.AirModePairingManager.PairingTrustState
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Quick Settings tile dialog for entering the 6-digit wireless debugging pairing code
 * directly over System Settings.
 */
class PairingTileService : TileService() {
    private var panel: Dialog? = null
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val pairing = (application as RemoteApp).pairingManager
        listening?.cancel()
        listening = MainScope().launch {
            pairing.state.collect { state ->
                val waiting = state in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE, PairingState.PAIRING)
                qsTile?.apply {
                    label = getString(R.string.pairing_tile_label)
                    icon = Icon.createWithResource(this@PairingTileService, R.drawable.ic_mark)
                    subtitle = getString(
                        when {
                            waiting -> R.string.pairing_tile_waiting
                            pairing.pairingTrustState.value == PairingTrustState.PAIRED -> R.string.adb_connected
                            else -> R.string.pairing_tile_subtitle
                        }
                    )
                    this.state = if (waiting) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                    updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::openPanel) else openPanel()
    }

    override fun onDestroy() {
        listening?.cancel()
        panel?.dismiss()
        super.onDestroy()
    }

    private fun openPanel() {
        if (panel?.isShowing == true) return
        val pairing = (application as RemoteApp).pairingManager
        val dialog = Dialog(this)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18).toFloat()
            }
        }
        val title = TextView(this).apply {
            text = getString(R.string.pairing_tile_label)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(25, 43, 35))
        }
        val status = TextView(this).apply {
            text = getString(R.string.pairing_tile_hint)
            textSize = 13f
            setTextColor(Color.rgb(90, 109, 100))
            setPadding(0, dp(6), 0, dp(10))
        }
        val codeInput = EditText(this).apply {
            hint = "000000"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            textSize = 20f
            gravity = Gravity.CENTER_HORIZONTAL
            setSingleLine(true)
        }
        val submit = Button(this).apply {
            text = getString(R.string.pairing_tile_submit)
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 111, 79))
                cornerRadius = dp(11).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(12) }
            setOnClickListener {
                val code = codeInput.text.toString().trim()
                if (!pairing.submitInAppPairingCode(code)) {
                    status.setText(R.string.pairing_failed)
                } else {
                    status.setText(R.string.adb_pairing)
                }
            }
        }
        root.addView(title)
        root.addView(status)
        root.addView(codeInput)
        root.addView(submit)
        dialog.setContentView(root)
        dialog.window?.setGravity(Gravity.BOTTOM)
        dialog.setCanceledOnTouchOutside(true)

        try {
            showDialog(dialog)
        } catch (error: WindowManager.BadTokenException) {
            Log.w("RemotePairingTile", "Quick Settings dialog unavailable", error)
            Toast.makeText(this, R.string.pairing_failed, Toast.LENGTH_SHORT).show()
            return
        }
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        panel = dialog
        if (!pairing.isShellReady) pairing.startRequiredPairing(PairingInput.APP)

        val watchJob = MainScope().launch {
            pairing.pairingTrustState.collect { trust ->
                if (trust == PairingTrustState.PAIRED) {
                    status.setText(R.string.adb_connected)
                    delay(1200)
                    if (dialog.isShowing) dialog.dismiss()
                }
            }
        }
        dialog.setOnDismissListener {
            watchJob.cancel()
            if (!pairing.isPreviouslyPaired) pairing.stopInAppPairing()
            if (panel === dialog) {
                panel = null
            }
        }
    }
}
