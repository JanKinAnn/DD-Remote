// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.AccessLock
import com.ybblab.ddremote.ConnectionLog
import com.ybblab.ddremote.R
import com.ybblab.ddremote.RemoteApp
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.AppShapes
import com.ybblab.ddremote.ui.theme.Ink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private enum class PasswordSavePhase { IDLE, SAVING }
private enum class PasswordEntryMode { INITIAL, CHANGE }

/**
 * Sets or changes the app's access password. The password is only checked during first-time pairing; changing it
 * does not revoke existing paired controllers (the devices page offers "revoke all" for that).
 */
@Composable
fun PasswordScreen(app: RemoteApp, onBack: () -> Unit, setup: Boolean = false, onNext: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val set by app.lock.isSet.collectAsStateWithLifecycle()
    val trustedEnvironment by app.trust.trustedEnvironment.collectAsStateWithLifecycle()
    var entry by remember { mutableStateOf<PasswordEntryMode?>(null) }
    var phase by remember { mutableStateOf(PasswordSavePhase.IDLE) }
    var saveFailed by remember { mutableStateOf(false) }
    val editPassword: () -> Unit = {
        entry = if (app.lock.isSet.value) PasswordEntryMode.CHANGE else PasswordEntryMode.INITIAL
    }

    if (entry != null || (setup && !set)) {
        val changing = entry == PasswordEntryMode.CHANGE
        val leaveEntry = {
            entry = null
            saveFailed = false
        }
        val goBack = {
            if (setup) onBack() else leaveEntry()
        }
        val saving = phase == PasswordSavePhase.SAVING
        BackHandler { if (!saving) goBack() }
        val commitPassword: (String) -> Unit = { password ->
            phase = PasswordSavePhase.SAVING
            saveFailed = false
            scope.launch {
                try {
                    withContext(Dispatchers.Default) {
                        app.lock.set(password, initialOnly = !changing)
                    }
                    app.scope.launch(Dispatchers.IO) {
                        runCatching {
                            app.connectionLog.append(
                                ConnectionLog.Type.PASSWORD,
                                JSONObject().put("action", if (changing) "changed" else "set"),
                            )
                        }.onFailure { Log.e("DDRemote", "Could not record the access password update", it) }
                    }
                    Toast.makeText(
                        context,
                        if (changing) R.string.ui_password_changed_toast else R.string.ui_password_on_toast,
                        Toast.LENGTH_SHORT,
                    ).show()
                    leaveEntry()
                    app.sessions.retry()
                    if (setup) onNext()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.e("DDRemote", "Could not save access password (${error.javaClass.simpleName})", error)
                    saveFailed = true
                } finally {
                    phase = PasswordSavePhase.IDLE
                }
            }
        }
        PasswordEntry(
            changing = changing,
            setup = setup,
            busy = saving,
            saveFailed = saveFailed,
            onBack = { if (!saving) goBack() },
        ) { password ->
            if (phase != PasswordSavePhase.IDLE) return@PasswordEntry
            commitPassword(password)
        }
        return
    }

    SubScreen(
        title = if (setup) "" else stringResource(R.string.ui_password_title),
        onBack = onBack,
        setupStep = if (setup) 3 else null,
        bottomBar = {
            if (setup) {
                SetupBottomBar(
                    primaryText = stringResource(if (set) R.string.ui_next else R.string.ui_password_new_title),
                    onPrimary = if (set) onNext else editPassword,
                )
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (setup) SETUP_PADDING else 16.dp, vertical = if (setup) SETUP_TOP_PADDING else 12.dp),
        ) {
            if (setup) {
                StepHeader(
                    title = stringResource(R.string.ui_password_new_title),
                    description = stringResource(R.string.ui_setup_password_desc),
                )
            } else {
                Card {
                    SettingRow(RemoteIcons.Lock, stringResource(if (set) R.string.ui_password_change else R.string.ui_password_new_title),
                        onClick = editPassword) { Chevron() }
                    SettingDivider()
                    ListRow(
                        stringResource(R.string.ui_trusted_env_title),
                        stringResource(R.string.ui_trusted_env_desc),
                        leading = { IconTile(RemoteIcons.Shield) },
                    ) {
                        RemoteSwitch(trustedEnvironment, onCheckedChange = { app.trust.setTrustedEnvironment(it) })
                    }
                }
                if (trustedEnvironment) GroupFooter(stringResource(R.string.ui_trusted_env_warning), warning = true)
                else GroupFooter(stringResource(R.string.ui_password_note))
            }
            if (setup) SetupGroupTitle(stringResource(R.string.ui_password_rules_title))
            else GroupTitle(stringResource(R.string.ui_password_rules_title), Modifier.padding(top = 24.dp))
            InfoPanel {
                InfoRuleItem(stringResource(R.string.ui_password_rule_wait), stringResource(R.string.ui_password_rule_wait_desc))
                InfoPanelDivider()
                InfoRuleItem(stringResource(R.string.ui_password_rule_remove), stringResource(R.string.ui_password_rule_remove_desc))
                InfoPanelDivider()
                InfoRuleItem(stringResource(R.string.ui_password_rule_alert), stringResource(R.string.ui_password_rule_alert_desc))
            }
            if (setup) SetupFooter(stringResource(R.string.ui_password_forgot))
            else GroupFooter(stringResource(R.string.ui_password_forgot))
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun PasswordEntry(
    changing: Boolean,
    setup: Boolean,
    busy: Boolean,
    saveFailed: Boolean,
    onBack: () -> Unit,
    onDone: (String) -> Unit,
) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val focus = remember { FocusRequester() }
    if (!setup) LaunchedEffect(Unit) { focus.requestFocus() }
    val submit = {
        if (!busy) {
            error = when (AccessLock.problem(first)) {
                AccessLock.Problem.LENGTH -> R.string.ui_password_length
                AccessLock.Problem.SIMPLE -> R.string.ui_password_simple
                null -> if (first != second) R.string.ui_password_mismatch else null
            }
            if (error == null) onDone(first)
        }
    }
    val horizontal = if (setup) SETUP_PADDING else 16.dp
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = Ink.primary,
        unfocusedBorderColor = Ink.cardBorder,
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Ink.fill,
        cursorColor = Ink.primary,
        focusedLabelColor = Ink.primary,
        unfocusedLabelColor = Ink.secondary,
    )
    val transformation = if (visible) VisualTransformation.None else PasswordVisualTransformation()
    val pageTitle = stringResource(if (changing) R.string.ui_password_change_title else R.string.ui_password_new_title)
    SubScreen(
        title = if (setup) "" else pageTitle,
        onBack = onBack,
        setupStep = if (setup) 3 else null,
        bottomBar = {
            Column(Modifier.imePadding()) {
                BottomAction(
                    text = stringResource(if (setup) R.string.ui_setup_password_save else R.string.ui_password_save),
                    enabled = !busy,
                    busy = busy,
                    horizontalPadding = horizontal,
                    height = if (setup) SETUP_BUTTON_HEIGHT else 44.dp,
                    labelSize = if (setup) SETUP_LABEL_SIZE else 14.5.sp,
                ) { submit() }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontal, vertical = if (setup) SETUP_TOP_PADDING else 8.dp),
        ) {
            if (setup) {
                StepHeader(pageTitle, stringResource(R.string.ui_setup_password_desc))
            }
            val fields: @Composable () -> Unit = {
                Column(
                    modifier = if (setup) Modifier else Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = first,
                        onValueChange = { first = it.filterNot(Char::isISOControl); error = null },
                        singleLine = true,
                        enabled = !busy,
                        shape = AppShapes.Control,
                        colors = fieldColors,
                        textStyle = if (setup) MaterialTheme.typography.bodyMedium.copy(fontSize = SETUP_LABEL_SIZE)
                            else MaterialTheme.typography.bodyLarge,
                        label = { Text(stringResource(R.string.ui_password_field), fontSize = if (setup) SETUP_BODY_SIZE else androidx.compose.ui.unit.TextUnit.Unspecified) },
                        visualTransformation = transformation,
                        trailingIcon = {
                            IconButton(onClick = { visible = !visible }) {
                                Icon(
                                    if (visible) RemoteIcons.EyeOff else RemoteIcons.Eye,
                                    contentDescription = stringResource(if (visible) R.string.ui_password_hide else R.string.ui_password_show),
                                    tint = Ink.secondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                    OutlinedTextField(
                        value = second,
                        onValueChange = { second = it.filterNot(Char::isISOControl); error = null },
                        singleLine = true,
                        enabled = !busy,
                        shape = AppShapes.Control,
                        colors = fieldColors,
                        textStyle = if (setup) MaterialTheme.typography.bodyMedium.copy(fontSize = SETUP_LABEL_SIZE)
                            else MaterialTheme.typography.bodyLarge,
                        label = { Text(stringResource(R.string.ui_password_again), fontSize = if (setup) SETUP_BODY_SIZE else androidx.compose.ui.unit.TextUnit.Unspecified) },
                        visualTransformation = transformation,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (setup) fields() else Card { fields() }
            val message = error ?: if (saveFailed) R.string.ui_password_save_failed else null
            if (setup) SetupFooter(stringResource(message ?: R.string.ui_setup_password_min), warning = message != null)
            else GroupFooter(stringResource(message ?: R.string.ui_password_hint), warning = message != null)
            if (setup) {
                Spacer(Modifier.height(12.dp))
                SetupOption(stringResource(R.string.ui_setup_password_guard),
                    stringResource(R.string.ui_setup_password_protection), RemoteIcons.Shield)
            }
        }
    }
}

/** The access password's state in a word, for the settings row. */
@Composable
internal fun passwordState(app: RemoteApp): String {
    val set by app.lock.isSet.collectAsStateWithLifecycle()
    return stringResource(if (set) R.string.ui_password_on else R.string.ui_password_pending)
}