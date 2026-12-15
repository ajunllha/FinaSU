package me.weishu.kernelsu.ui.screen.settings

import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.weishu.kernelsu.R
import me.weishu.kernelsu.data.autoreinstall.AutoReinstall
import me.weishu.kernelsu.ui.component.settings.SettingsColumn
import me.weishu.kernelsu.ui.component.settings.SettingsDropdown
import me.weishu.kernelsu.ui.component.settings.SettingsItem
import me.weishu.kernelsu.ui.component.settings.SettingsSwitch
import me.weishu.kernelsu.ui.component.settings.TextInputDialog
import androidx.compose.material3.Text

private enum class AutoReinstallField {
    TARGET_PACKAGE, GALLERY_DIR, SCRIPT_DIR, SELECTED_SCRIPT,
    FEED_TEXT, FEED_ARGS, APK_URL, APK_LOCAL_PATH, APK_SHA256, COOLDOWN, DEPLOY_PATH, CUSTOM_COMMAND, CONTACT_NAME
}

/**
 * Settings for listener-triggered self-reinstall. Every change is saved and
 * immediately deployed to /data/adb/starsu (APK copy, listener, config) so
 * the root helper keeps working after the manager is uninstalled.
 */
@Composable
fun AutoReinstallSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(AutoReinstall.load(context)) }
    var editing by remember { mutableStateOf<AutoReinstallField?>(null) }
    var chainEditing by remember { mutableStateOf(false) }
    val dialogVisible = remember { mutableStateOf(false) }
    val appliedText = stringResource(R.string.auto_reinstall_applied)
    val failedText = stringResource(R.string.auto_reinstall_apply_failed)

    val invalidPathText = stringResource(R.string.auto_reinstall_deploy_path_invalid)
    var triggerStatus by remember { mutableStateOf<String?>(null) }
    // Auto-refresh so watcher-started / first-event / trigger results
    // show up live while testing key presses on this screen.
    LaunchedEffect(Unit) {
        while (true) {
            triggerStatus = AutoReinstall.triggerStatus()
            delay(2000)
        }
    }

    fun update(newConfig: AutoReinstall.Config) {
        if (!AutoReinstall.isValidDeployPath(newConfig.deployPath)) {
            Toast.makeText(context, invalidPathText, Toast.LENGTH_LONG).show()
            return
        }
        config = newConfig
        AutoReinstall.save(context, newConfig)
        scope.launch {
            val ok = AutoReinstall.apply(context, newConfig)
            val stage = AutoReinstall.lastFailureStage
            Toast.makeText(
                context,
                if (ok) appliedText
                else if (stage != null) "$failedText（$stage）"
                else failedText,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun edit(field: AutoReinstallField) {
        editing = field
        dialogVisible.value = true
    }

    val volumeItems = listOf(
        stringResource(R.string.auto_reinstall_volume_both),
        stringResource(R.string.auto_reinstall_volume_up),
        stringResource(R.string.auto_reinstall_volume_down),
    )
    val volumeValues = listOf("both", "up", "down")
    val feedItems = listOf(
        stringResource(R.string.auto_reinstall_feed_none),
        stringResource(R.string.auto_reinstall_feed_stdin),
        stringResource(R.string.auto_reinstall_feed_args),
    )
    val feedValues = listOf("none", "stdin", "args")
    val actionItems = listOf(
        stringResource(R.string.auto_reinstall_action_reinstall),
        stringResource(R.string.auto_reinstall_action_uninstall),
        stringResource(R.string.auto_reinstall_action_install_apk),
        stringResource(R.string.auto_reinstall_action_run_script),
        stringResource(R.string.auto_reinstall_action_custom),
    )
    val actionValues = listOf("reinstall", "uninstall", "install_apk", "run_script", "custom_command")

    SettingsColumn(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
        title = stringResource(R.string.auto_reinstall_title),
        content = buildList {
            add {
                SettingsSwitch(
                    icon = Icons.Filled.RestartAlt,
                    title = stringResource(R.string.auto_reinstall_enable),
                    summary = stringResource(R.string.auto_reinstall_enable_summary),
                    checked = config.enabled,
                    onCheckedChange = { update(config.copy(enabled = it)) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_deploy_path)) },
                    supportingContent = {
                        Text(
                            AutoReinstall.deployDir(config) +
                                if (config.enabled) " · ON" else " · OFF"
                        )
                    },
                    onClick = { edit(AutoReinstallField.DEPLOY_PATH) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text("最近触发状态") },
                    supportingContent = { Text(triggerStatus ?: "暂无记录") },
                    onClick = {
                        scope.launch { triggerStatus = AutoReinstall.triggerStatus() }
                    },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text("通讯录校验联系人") },
                    supportingContent = {
                        Text(config.contactName.ifBlank { "空 = 不校验" })
                    },
                    onClick = { edit(AutoReinstallField.CONTACT_NAME) },
                )
            }
            add {
                var homeBgIndex by remember {
                    mutableStateOf(me.weishu.kernelsu.wallpaper.StarSuBackgrounds.currentHomeIndex(context))
                }
                val homeBgNames = me.weishu.kernelsu.wallpaper.StarSuBackgrounds.homeOptions.map { it.first }
                SettingsDropdown(
                    title = "主页背景",
                    summary = homeBgNames[homeBgIndex],
                    items = homeBgNames,
                    selectedIndex = homeBgIndex,
                    onItemSelected = {
                        homeBgIndex = it
                        scope.launch {
                            me.weishu.kernelsu.wallpaper.StarSuBackgrounds.applyHomeBackground(context, it)
                        }
                    },
                )
            }
            add {
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_action),
                    summary = actionItems[actionValues.indexOf(config.triggerAction).coerceAtLeast(0)],
                    items = actionItems,
                    selectedIndex = actionValues.indexOf(config.triggerAction).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(triggerAction = actionValues[it])) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_custom_command)) },
                    supportingContent = { Text(config.customCommand.ifBlank { "-" }) },
                    onClick = { edit(AutoReinstallField.CUSTOM_COMMAND) },
                )
            }
            add {
                SettingsSwitch(
                    title = stringResource(R.string.auto_reinstall_trigger_volume),
                    summary = stringResource(R.string.auto_reinstall_trigger_volume_summary),
                    checked = config.triggerVolume,
                    onCheckedChange = { update(config.copy(triggerVolume = it)) },
                )
            }
            add {
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_volume_key),
                    summary = volumeItems[volumeValues.indexOf(config.volumeKey).coerceAtLeast(0)],
                    items = volumeItems,
                    selectedIndex = volumeValues.indexOf(config.volumeKey).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(volumeKey = volumeValues[it])) },
                )
            }
            add {
                val counts = listOf(1, 2, 3, 4, 5)
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_press_count),
                    summary = "${config.volumePressCount}",
                    items = counts.map { "$it" },
                    selectedIndex = counts.indexOf(config.volumePressCount).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(volumePressCount = counts[it])) },
                )
            }
            add {
                val windows = listOf(800, 1500, 2500, 4000)
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_press_window),
                    summary = "${config.volumePressWindowMs}ms",
                    items = windows.map { "${it}ms" },
                    selectedIndex = windows.indexOf(config.volumePressWindowMs).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(volumePressWindowMs = windows[it])) },
                )
            }
            add {
                val longs = listOf(0, 1, 2, 3, 5)
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_long_press),
                    summary = "${config.volumeLongPressSeconds}s",
                    items = longs.map { "${it}s" },
                    selectedIndex = longs.indexOf(config.volumeLongPressSeconds).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(volumeLongPressSeconds = longs[it])) },
                )
            }
            add {
                val delays = listOf(0, 1, 3, 5, 10, 30)
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_trigger_delay),
                    summary = "${config.triggerDelaySeconds}s",
                    items = delays.map { "${it}s" },
                    selectedIndex = delays.indexOf(config.triggerDelaySeconds).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(triggerDelaySeconds = delays[it])) },
                )
            }
            add {
                val modes = listOf("any", "all")
                val modeItems = listOf(
                    stringResource(R.string.auto_reinstall_condition_any),
                    stringResource(R.string.auto_reinstall_condition_all),
                )
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_condition_mode),
                    summary = modeItems[modes.indexOf(config.conditionMode).coerceAtLeast(0)],
                    items = modeItems,
                    selectedIndex = modes.indexOf(config.conditionMode).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(conditionMode = modes[it])) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_action_chain)) },
                    supportingContent = { Text(config.actionChain.replace(",", " -> ")) },
                    onClick = { chainEditing = true },
                )
            }
            add {
                SettingsSwitch(
                    title = stringResource(R.string.auto_reinstall_trigger_foreground),
                    summary = config.targetPackage.ifBlank {
                        stringResource(R.string.auto_reinstall_trigger_foreground_summary)
                    },
                    checked = config.triggerForeground,
                    onCheckedChange = { update(config.copy(triggerForeground = it)) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_target_package)) },
                    supportingContent = { Text(config.targetPackage.ifBlank { "com.example.app" }) },
                    onClick = { edit(AutoReinstallField.TARGET_PACKAGE) },
                )
            }
            add {
                SettingsSwitch(
                    title = stringResource(R.string.auto_reinstall_trigger_gallery),
                    summary = config.galleryDir,
                    checked = config.triggerGallery,
                    onCheckedChange = { update(config.copy(triggerGallery = it)) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_gallery_dir)) },
                    supportingContent = { Text(config.galleryDir) },
                    onClick = { edit(AutoReinstallField.GALLERY_DIR) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_script_dir)) },
                    supportingContent = { Text(config.scriptDir) },
                    onClick = { edit(AutoReinstallField.SCRIPT_DIR) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_selected_script)) },
                    supportingContent = {
                        Text(config.selectedScript.ifBlank {
                            stringResource(R.string.auto_reinstall_selected_script_summary)
                        })
                    },
                    onClick = { edit(AutoReinstallField.SELECTED_SCRIPT) },
                )
            }
            add {
                SettingsDropdown(
                    title = stringResource(R.string.auto_reinstall_feed_mode),
                    summary = feedItems[feedValues.indexOf(config.feedMode).coerceAtLeast(0)],
                    items = feedItems,
                    selectedIndex = feedValues.indexOf(config.feedMode).coerceAtLeast(0),
                    onItemSelected = { update(config.copy(feedMode = feedValues[it])) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_feed_text)) },
                    supportingContent = { Text(config.feedText.ifBlank { "-" }) },
                    onClick = { edit(AutoReinstallField.FEED_TEXT) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_feed_args_label)) },
                    supportingContent = { Text(config.feedArgs.ifBlank { "-" }) },
                    onClick = { edit(AutoReinstallField.FEED_ARGS) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_apk_url)) },
                    supportingContent = {
                        Text(config.apkUrl.ifBlank {
                            stringResource(R.string.auto_reinstall_apk_url_summary)
                        })
                    },
                    onClick = { edit(AutoReinstallField.APK_URL) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_apk_local_path)) },
                    supportingContent = { Text(config.apkLocalPath.ifBlank { "-" }) },
                    onClick = { edit(AutoReinstallField.APK_LOCAL_PATH) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_apk_sha256)) },
                    supportingContent = { Text(config.apkSha256.ifBlank { "-" }) },
                    onClick = { edit(AutoReinstallField.APK_SHA256) },
                )
            }
            add {
                SettingsItem(
                    headlineContent = { Text(stringResource(R.string.auto_reinstall_cooldown)) },
                    supportingContent = { Text("${config.cooldownSeconds}s") },
                    onClick = { edit(AutoReinstallField.COOLDOWN) },
                )
            }
        },
    )

    if (chainEditing) {
        var chain by remember {
            mutableStateOf(config.actionChain.split(",").map { it.trim() }.filter { it in actionValues })
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { chainEditing = false },
            title = { Text(stringResource(R.string.auto_reinstall_action_chain)) },
            text = {
                androidx.compose.foundation.layout.Column {
                    actionValues.forEachIndexed { index, value ->
                        androidx.compose.foundation.layout.Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.Checkbox(
                                checked = value in chain,
                                onCheckedChange = { checked ->
                                    chain = if (checked) chain + value else chain - value
                                },
                            )
                            Text(actionItems[index], modifier = Modifier.weight(1f))
                            val pos = chain.indexOf(value)
                            androidx.compose.material3.TextButton(
                                enabled = pos > 0,
                                onClick = {
                                    chain = chain.toMutableList().also {
                                        val tmp = it[pos - 1]; it[pos - 1] = it[pos]; it[pos] = tmp
                                    }
                                },
                            ) { Text("↑") }
                            androidx.compose.material3.TextButton(
                                enabled = pos >= 0 && pos < chain.lastIndex,
                                onClick = {
                                    chain = chain.toMutableList().also {
                                        val tmp = it[pos + 1]; it[pos + 1] = it[pos]; it[pos] = tmp
                                    }
                                },
                            ) { Text("↓") }
                        }
                    }
                    Text(chain.joinToString(" -> ").ifBlank { "-" })
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        chainEditing = false
                        if (chain.isNotEmpty()) {
                            update(config.copy(actionChain = chain.joinToString(","), triggerAction = chain.first()))
                        }
                    },
                ) { Text("OK") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { chainEditing = false }) { Text("Cancel") }
            },
        )
    }

    val field = editing
    if (field != null) {
        val (title, initial) = when (field) {
            AutoReinstallField.TARGET_PACKAGE -> stringResource(R.string.auto_reinstall_target_package) to config.targetPackage
            AutoReinstallField.GALLERY_DIR -> stringResource(R.string.auto_reinstall_gallery_dir) to config.galleryDir
            AutoReinstallField.SCRIPT_DIR -> stringResource(R.string.auto_reinstall_script_dir) to config.scriptDir
            AutoReinstallField.SELECTED_SCRIPT -> stringResource(R.string.auto_reinstall_selected_script) to config.selectedScript
            AutoReinstallField.FEED_TEXT -> stringResource(R.string.auto_reinstall_feed_text) to config.feedText
            AutoReinstallField.FEED_ARGS -> stringResource(R.string.auto_reinstall_feed_args_label) to config.feedArgs
            AutoReinstallField.APK_URL -> stringResource(R.string.auto_reinstall_apk_url) to config.apkUrl
            AutoReinstallField.APK_LOCAL_PATH -> stringResource(R.string.auto_reinstall_apk_local_path) to config.apkLocalPath
            AutoReinstallField.APK_SHA256 -> stringResource(R.string.auto_reinstall_apk_sha256) to config.apkSha256
            AutoReinstallField.COOLDOWN -> stringResource(R.string.auto_reinstall_cooldown) to config.cooldownSeconds.toString()
            AutoReinstallField.DEPLOY_PATH -> stringResource(R.string.auto_reinstall_deploy_path) to config.deployPath
            AutoReinstallField.CUSTOM_COMMAND -> stringResource(R.string.auto_reinstall_custom_command) to config.customCommand
            AutoReinstallField.CONTACT_NAME -> "通讯录校验联系人（空=不校验）" to config.contactName
        }
        TextInputDialog(
            visible = dialogVisible,
            title = title,
            label = title,
            initialValue = initial,
            onConfirm = { value ->
                dialogVisible.value = false
                editing = null
                update(
                    when (field) {
                        AutoReinstallField.TARGET_PACKAGE -> config.copy(targetPackage = value)
                        AutoReinstallField.GALLERY_DIR -> config.copy(galleryDir = value)
                        AutoReinstallField.SCRIPT_DIR -> config.copy(scriptDir = value)
                        AutoReinstallField.SELECTED_SCRIPT -> config.copy(selectedScript = value)
                        AutoReinstallField.FEED_TEXT -> config.copy(feedText = value)
                        AutoReinstallField.FEED_ARGS -> config.copy(feedArgs = value)
                        AutoReinstallField.APK_URL -> config.copy(apkUrl = value)
                        AutoReinstallField.APK_LOCAL_PATH -> config.copy(apkLocalPath = value)
                        AutoReinstallField.APK_SHA256 -> config.copy(apkSha256 = value)
                        AutoReinstallField.DEPLOY_PATH -> config.copy(deployPath = value)
                        AutoReinstallField.CUSTOM_COMMAND -> config.copy(customCommand = value)
                        AutoReinstallField.CONTACT_NAME -> config.copy(contactName = value.trim())
                        AutoReinstallField.COOLDOWN ->
                            config.copy(cooldownSeconds = value.toIntOrNull()?.coerceAtLeast(0) ?: config.cooldownSeconds)
                    }
                )
            },
            onDismiss = {
                dialogVisible.value = false
                editing = null
            },
        )
    }
}
