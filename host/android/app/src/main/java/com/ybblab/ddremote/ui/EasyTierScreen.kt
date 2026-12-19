// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.R
import com.ybblab.ddremote.RemoteApp
import com.ybblab.ddremote.ui.icons.RemoteIcons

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

    SubScreen(stringResource(R.string.ui_easytier_title), onBack = onBack) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            Card {
                ListRow(stringResource(R.string.ui_easytier_enable), stringResource(R.string.ui_easytier_desc),
                    leading = { IconTile(RemoteIcons.Network) }) {
                    RemoteSwitch(enabled, onCheckedChange = { enabled = it })
                }
            }
            GroupFooter(stringResource(R.string.ui_easytier_hint))
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { if (it.length <= 64) name = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.ui_easytier_name)) },
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = secret,
                onValueChange = { if (it.length <= 128) secret = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                label = {
                    Text(stringResource(if (state.hasSecret) R.string.ui_easytier_secret_keep else R.string.ui_easytier_secret))
                },
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = peers,
                onValueChange = { if (it.length <= 2048) peers = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.ui_easytier_peers)) },
                minLines = 3,
                maxLines = 6,
            )
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                PrimaryButton(stringResource(R.string.ui_easytier_save), onClick = {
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
                })
            }
            GroupTitle(stringResource(R.string.ui_easytier_status_title), Modifier.padding(top = 22.dp))
            InfoPanel {
                InfoRuleItem(statusText, if (errorText.isEmpty()) stringResource(R.string.ui_easytier_status_hint) else errorText)
                if (state.linkedAddress.isNotEmpty()) {
                    InfoPanelDivider()
                    InfoRuleItem(stringResource(R.string.ui_easytier_linked), state.linkedAddress + "/32")
                }
            }
            message?.let {
                Spacer(Modifier.height(10.dp))
                Text(stringResource(it), style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(28.dp))
        }
    }
}