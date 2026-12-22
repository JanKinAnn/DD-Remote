// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.access.AccessController
import com.ybblab.ddremote.R
import com.ybblab.ddremote.adb.AirModePairingManager.PairingState
import com.ybblab.ddremote.adb.AirModePairingManager.PairingTrustState
import com.ybblab.ddremote.adb.messageRes
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.AppShapes
import com.ybblab.ddremote.ui.theme.Ink
import com.ybblab.ddremote.ui.theme.StatusWarning

/**
 * The pairing code typed inside the app, for split screen, a small window or the Quick Settings tile:
 * a status line, six digit boxes and a phone keypad. The sixth digit sends the code, so there is no
 * separate button; a wrong code clears the boxes for another try. Once paired it gives way to a
 * success mark, with [onDone] as its button where the pad has a page of its own.
 */
@Composable
internal fun PairingCodePad(controller: AccessController, onDone: (() -> Unit)? = null) {
    val state by controller.state.collectAsStateWithLifecycle()
    // A code is valid for one system dialog, so keep it out of saved instance state.
    var code by remember { mutableStateOf("") }
    val pairing = state.pairingState
    val paired = state.trust == PairingTrustState.PAIRED
    val working = pairing == PairingState.PAIRING || pairing == PairingState.CONNECTING
    val editable = !paired && (pairing == PairingState.DISCOVERING || pairing == PairingState.AWAITING_CODE)
    val failure = state.pairingFailure

    fun type(digit: Char) {
        if (!editable || code.length >= 6) return
        code += digit
        if (code.length == 6) {
            controller.submitInAppPairingCode(code)
            code = ""
        }
    }

    if (paired && !working && failure == null) {
        PairingSuccess(onDone)
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 32.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when {
                working -> CircularProgressIndicator(Modifier.size(14.dp), color = Ink.secondary, strokeWidth = 2.dp)
                paired && failure == null -> Icon(RemoteIcons.Check, null, Modifier.size(16.dp), tint = Ink.primary)
                else -> Box(Modifier.size(8.dp).background(
                    when {
                        failure != null -> StatusWarning
                        pairing == PairingState.AWAITING_CODE -> Ink.primary
                        else -> Ink.tertiary
                    }, CircleShape))
            }
            Text(
                stringResource(when {
                    failure != null -> failure.messageRes()
                    pairing == PairingState.PAIRING -> R.string.pairing_in_progress
                    pairing == PairingState.CONNECTING -> R.string.pairing_connecting
                    paired -> R.string.pairing_paired
                    pairing == PairingState.AWAITING_CODE -> R.string.pairing_code_found
                    else -> R.string.pairing_code_waiting
                }),
                style = MaterialTheme.typography.bodySmall,
                color = if (failure == null) Ink.secondary else StatusWarning,
                modifier = Modifier.weight(1f)
            )
        }
        if (paired && !working) return@Column

        val codeLabel = stringResource(R.string.pairing_in_app_code_label)
        Row(
            Modifier.fillMaxWidth().clearAndSetSemantics {
                contentDescription = if (code.isEmpty()) codeLabel else "$codeLabel, ${code.toList().joinToString(" ")}"
            },
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            repeat(6) { index ->
                val digit = code.getOrNull(index)
                val next = editable && index == code.length
                Surface(
                    Modifier.weight(1f).height(44.dp), shape = AppShapes.Small,
                    color = if (digit == null) Color.Transparent else Ink.fill,
                    border = BorderStroke(if (next) 1.5.dp else 1.dp,
                        if (next) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (digit != null) Text(digit.toString(), style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Medium, color = Ink.primary)
                    }
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        for (row in listOf("123", "456", "789", " 0<")) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (key in row) when (key) {
                    ' ' -> Spacer(Modifier.weight(1f))
                    '<' -> PadKey(Modifier.weight(1f), enabled = editable && code.isNotEmpty(), quiet = true,
                        onClick = { code = code.dropLast(1) }) {
                        Icon(RemoteIcons.Backspace, stringResource(R.string.pairing_tile_delete), Modifier.size(20.dp))
                    }
                    else -> PadKey(Modifier.weight(1f), enabled = editable, onClick = { type(key) }) {
                        Text(key.toString(), style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        }
        Text(stringResource(R.string.pairing_code_auto), style = MaterialTheme.typography.labelMedium,
            color = Ink.tertiary, modifier = Modifier.align(Alignment.CenterHorizontally))
        if (!paired && !working && !editable) {
            Spacer(Modifier.height(4.dp))
            PrimaryActionButton(
                text = stringResource(R.string.ui_retry),
                onClick = { controller.startPairing(com.ybblab.ddremote.adb.AirModePairingManager.PairingInput.APP) },
            )
        }
    }
}

@Composable
private fun PairingSuccess(onDone: (() -> Unit)?) {
    val scale = remember { Animatable(0.6f) }
    LaunchedEffect(Unit) { scale.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMediumLow)) }
    Column(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.size(76.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value }
                .background(Ink.primary.copy(alpha = 0.12f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Box(Modifier.size(52.dp).background(Ink.primary, CircleShape), contentAlignment = Alignment.Center) {
                Icon(RemoteIcons.Check, null, Modifier.size(28.dp), tint = Color.White)
            }
        }
        Spacer(Modifier.height(18.dp))
        Text(stringResource(R.string.pairing_success_title), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium, color = Ink.primary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.pairing_success_desc), style = MaterialTheme.typography.bodyMedium,
            color = Ink.secondary, textAlign = TextAlign.Center)
        if (onDone != null) {
            Spacer(Modifier.height(24.dp))
            Surface(
                onClick = onDone, modifier = Modifier.fillMaxWidth().height(48.dp), shape = AppShapes.Control,
                color = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.surface
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.pairing_success_back), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun PadKey(
    modifier: Modifier,
    enabled: Boolean,
    quiet: Boolean = false,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Surface(
        onClick = onClick, modifier = modifier.height(48.dp), enabled = enabled,
        shape = AppShapes.Control,
        color = if (quiet) Color.Transparent else Ink.fill,
        contentColor = if (enabled) Ink.primary else Ink.tertiary
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
