// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.R
import com.ybblab.ddremote.RemoteApp
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.AppShapes
import com.ybblab.ddremote.ui.theme.Ink

/**
 * Host-side EasyTier settings. The host publishes the current Wi-Fi address through a bundled EasyTier node
 * (no TUN), so controllers may still reach the normal port after LAN direct is unavailable. Either side may run
 * EasyTier alone.
 */
@Composable
fun EasyTierScreen(app: RemoteApp, onBack: () -> Unit) {
    val state by app.easytier.state.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(state.enabled) }
    var name by remember { mutableStateOf(state.networkName) }
    var secret by remember { mutableStateOf("") }
    var secretVisible by remember { mutableStateOf(false) }
    var peers by remember { mutableStateOf(state.peers.joinToString("\n")) }
    var message by remember { mutableStateOf<Int?>(null) }
    val statusText = when (state.status) {
        "running" -> stringResource(R.string.ui_easytier_status_running)
        "starting" -> stringResource(R.string.ui_easytier_status_starting)
        "error" -> stringResource(R.string.ui_easytier_status_error)
        "unavailable" -> stringResource(R.string.ui_easytier_status_unavailable)
        else -> stringResource(R.string.ui_easytier_status_stopped)
    }
    val errorText = when (state.lastError) {
        "easytier_missing" -> stringResource(R.string.ui_easytier_error_missing)
        "wifi_unavailable" -> stringResource(R.string.ui_easytier_error_wifi)
        "process_exited" -> stringResource(R.string.ui_easytier_error_exited)
        "port_11010_conflict" -> stringResource(R.string.ui_easytier_error_port)
        "start_failed", "config_write_failed" -> stringResource(R.string.ui_easytier_error_start)
        "", "none" -> ""
        else -> state.lastError
    }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = Ink.primary,
        unfocusedBorderColor = Ink.cardBorder,
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Ink.fill,
        cursorColor = Ink.primary,
        focusedLabelColor = Ink.primary,
        unfocusedLabelColor = Ink.secondary,
    )
    val save = {
        val err = app.easytier.update(
            enabled = enabled,
            networkName = name,
            newSecret = secret,
            peers = peers.split('\n'),
        )
        message = when (err) {
            null -> {
                secret = ""
                if (enabled) app.easytier.start()
                R.string.ui_easytier_saved
            }
            "invalid_network_name" -> R.string.ui_easytier_error_name
            "invalid_network_secret" -> R.string.ui_easytier_error_secret
            "invalid_peers" -> R.string.ui_easytier_error_peers
            else -> R.string.ui_easytier_error_start
        }
    }

    SubScreen(
        title = stringResource(R.string.ui_easytier_title),
        onBack = onBack,
        bottomBar = {
            Column(Modifier.imePadding()) {
                BottomAction(text = stringResource(R.string.ui_easytier_save), horizontalPadding = 16.dp, height = 44.dp) { save() }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Card {
                ListRow(
                    stringResource(R.string.ui_easytier_enable),
                    stringResource(R.string.ui_easytier_desc),
                    leading = { IconTile(RemoteIcons.Network) },
                ) {
                    RemoteSwitch(enabled, onCheckedChange = { enabled = it; message = null })
                }
            }
            GroupFooter(stringResource(R.string.ui_easytier_hint))

            GroupTitle(stringResource(R.string.ui_easytier_config_title), Modifier.padding(top = 20.dp))
            Card {
                Column(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { if (it.length <= 64) { name = it.filterNot(Char::isISOControl); message = null } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = AppShapes.Control,
                        colors = fieldColors,
                        textStyle = MaterialTheme.typography.bodyLarge,
                        label = { Text(stringResource(R.string.ui_easytier_name)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                    )
                    OutlinedTextField(
                        value = secret,
                        onValueChange = { if (it.length <= 128) { secret = it.filterNot(Char::isISOControl); message = null } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = AppShapes.Control,
                        colors = fieldColors,
                        textStyle = MaterialTheme.typography.bodyLarge,
                        visualTransformation = if (secretVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        label = {
                            Text(stringResource(if (state.hasSecret) R.string.ui_easytier_secret_keep else R.string.ui_easytier_secret))
                        },
                        trailingIcon = {
                            IconButton(onClick = { secretVisible = !secretVisible }) {
                                Icon(
                                    if (secretVisible) RemoteIcons.EyeOff else RemoteIcons.Eye,
                                    contentDescription = stringResource(if (secretVisible) R.string.ui_password_hide else R.string.ui_password_show),
                                    tint = Ink.secondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                    )
                    OutlinedTextField(
                        value = peers,
                        onValueChange = { if (it.length <= 2048) { peers = it; message = null } },
                        modifier = Modifier.fillMaxWidth(),
                        shape = AppShapes.Control,
                        colors = fieldColors,
                        textStyle = MaterialTheme.typography.bodyLarge,
                        label = { Text(stringResource(R.string.ui_easytier_peers)) },
                        minLines = 3,
                        maxLines = 6,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                }
            }
            message?.let {
                GroupFooter(stringResource(it), warning = it != R.string.ui_easytier_saved)
            }

            GroupTitle(stringResource(R.string.ui_easytier_status_title), Modifier.padding(top = 20.dp))
            InfoPanel {
                InfoRuleItem(statusText, if (errorText.isEmpty()) stringResource(R.string.ui_easytier_status_hint) else errorText)
                if (state.linkedAddress.isNotEmpty()) {
                    InfoPanelDivider()
                    InfoRuleItem(stringResource(R.string.ui_easytier_linked), state.linkedAddress + "/32")
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}