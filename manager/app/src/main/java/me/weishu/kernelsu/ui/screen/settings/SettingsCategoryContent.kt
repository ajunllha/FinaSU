package me.weishu.kernelsu.ui.screen.settings

import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Rule
import androidx.compose.material.icons.filled.Adb
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LayersClear
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhonelinkLock
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.weishu.kernelsu.R
import me.weishu.kernelsu.data.model.FolkMountMode
import me.weishu.kernelsu.data.model.FolkMountProvider
import me.weishu.kernelsu.data.model.NomountDriverState
import me.weishu.kernelsu.ui.component.KsuIsValid
import me.weishu.kernelsu.ui.component.folkMountWarningText
import me.weishu.kernelsu.ui.component.settings.SettingsColumn
import me.weishu.kernelsu.ui.component.settings.SettingsDropdown
import me.weishu.kernelsu.ui.component.settings.SettingsItem
import me.weishu.kernelsu.ui.component.settings.SettingsSwitch
import me.weishu.kernelsu.ui.screen.nomount.nomountUnavailableReason

/**
 * Contents of each settings category, split out of the old flat hub. Every function emits its own
 * [SettingsColumn] groups; the hosting screen owns the scroll container, so these stay layout-free
 * and mirror each other's spacing.
 */

private val GroupModifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp)

/** Which text of the custom home card the shared text dialog is currently editing. */
private enum class SupportLinksCustomField { TITLE, SUBTITLE, URL }

/** Whether [value] is a link the home card can safely hand to the browser. */
internal fun isSupportedLinkUrl(value: String): Boolean =
    Uri.parse(value.trim()).scheme?.lowercase() in setOf("http", "https")

@Composable
fun GeneralCategoryContent(uiState: SettingsUiState, actions: SettingsScreenActions) {
    KsuIsValid {
        SettingsColumn(
            modifier = GroupModifier,
            content = listOf(
                {
                    SettingsSwitch(
                        icon = Icons.Filled.SystemUpdate,
                        title = stringResource(id = R.string.settings_check_update),
                        summary = stringResource(id = R.string.settings_check_update_summary),
                        checked = uiState.checkUpdate,
                        onCheckedChange = actions.onSetCheckUpdate
                    )
                },
                {
                    SettingsSwitch(
                        icon = Icons.Filled.SystemUpdateAlt,
                        title = stringResource(R.string.settings_check_patch_update),
                        summary = stringResource(R.string.settings_check_patch_update_summary),
                        checked = uiState.checkPatchUpdate,
                        onCheckedChange = actions.onSetCheckPatchUpdate,
                    )
                },
                {
                    SettingsSwitch(
                        icon = Icons.Filled.SystemUpdateAlt,
                        title = stringResource(id = R.string.settings_module_check_update),
                        summary = stringResource(id = R.string.settings_check_update_summary),
                        checked = uiState.checkModuleUpdate,
                        onCheckedChange = actions.onSetCheckModuleUpdate
                    )
                },
                {
                    SettingsSwitch(
                        icon = Icons.Filled.Speed,
                        title = stringResource(id = R.string.settings_github_mirror),
                        summary = stringResource(id = R.string.settings_github_mirror_summary),
                        checked = uiState.githubMirror,
                        onCheckedChange = actions.onSetGithubMirror
                    )
                }
            )
        )
    }

    val profileTemplate = stringResource(id = R.string.settings_profile_template)
    KsuIsValid {
        SettingsColumn(
            modifier = GroupModifier,
            content = listOf {
                SettingsItem(
                    onClick = actions.onOpenProfileTemplate,
                    headlineContent = { Text(profileTemplate) },
                    supportingContent = { Text(stringResource(id = R.string.settings_profile_template_summary)) },
                    leadingContent = { Icon(Icons.Filled.Description, profileTemplate) },
                    trailingContent = {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                    }
                )
            }
        )
    }

    val appLanguage = stringResource(id = R.string.settings_app_language)
    SettingsColumn(
        modifier = GroupModifier,
        content = listOf {
            SettingsItem(
                onClick = actions.onOpenLanguage,
                headlineContent = { Text(appLanguage) },
                supportingContent = { Text(stringResource(id = R.string.settings_app_language_summary)) },
                leadingContent = { Icon(Icons.Filled.Translate, appLanguage) },
                trailingContent = {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                }
            )
        }
    )
}

@Composable
fun BehaviorCategoryContent(uiState: SettingsUiState, actions: SettingsScreenActions) {
    NavigationSettingsSection(uiState, actions)

    KsuIsValid {
        val suCompatModeItems = listOf(
            stringResource(id = R.string.settings_mode_enable_by_default),
            stringResource(id = R.string.settings_mode_disable_until_reboot),
            stringResource(id = R.string.settings_mode_disable_always),
        )

        SettingsColumn(
            modifier = GroupModifier,
            content = listOf(
                {
                    val suSummary = when (uiState.suCompatStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                        else -> stringResource(id = R.string.settings_sucompat_summary)
                    }
                    SettingsDropdown(
                        icon = Icons.Filled.AdminPanelSettings,
                        title = stringResource(id = R.string.settings_sucompat),
                        summary = suSummary,
                        items = suCompatModeItems,
                        enabled = uiState.suCompatStatus == "supported",
                        selectedIndex = uiState.suCompatMode,
                        onItemSelected = actions.onSetSuCompatMode
                    )
                },
                {
                    SettingsSwitch(
                        icon = Icons.Filled.RestartAlt,
                        title = stringResource(id = R.string.settings_soft_reboot),
                        summary = stringResource(id = R.string.settings_soft_reboot_summary),
                        enabled = !uiState.isLateLoadMode,
                        checked = uiState.isLateLoadMode || uiState.useSoftReboot,
                        onCheckedChange = actions.onSetUseSoftReboot
                    )
                },
                {
                    SettingsSwitch(
                        icon = Icons.Filled.DeveloperMode,
                        title = stringResource(id = R.string.enable_web_debugging),
                        summary = stringResource(id = R.string.enable_web_debugging_summary),
                        checked = uiState.enableWebDebugging,
                        onCheckedChange = actions.onSetEnableWebDebugging
                    )
                },
                {
                    SettingsSwitch(
                        icon = Icons.Filled.FlashOn,
                        title = stringResource(id = R.string.settings_auto_jailbreak),
                        summary = stringResource(id = R.string.settings_auto_jailbreak_summary),
                        enabled = uiState.isLateLoadMode,
                        checked = uiState.autoJailbreak,
                        onCheckedChange = actions.onSetAutoJailbreak
                    )
                }
            )
        )
    }

    ModuleCardSettingsSection()
    ModuleBannerSettingsSection()
}

@Composable
fun FunctionCategoryContent(uiState: SettingsUiState, actions: SettingsScreenActions) {
    KsuIsValid {
        if (uiState.externalFeatureChanges.isNotEmpty()) {
            SettingsColumn(
                modifier = GroupModifier,
                content = listOf {
                    SettingsItem(
                        leadingContent = { Icon(Icons.Filled.Warning, null) },
                        headlineContent = { Text(stringResource(R.string.feature_external_changes_title)) },
                        supportingContent = {
                            val details = mutableListOf<String>()
                            for (change in uiState.externalFeatureChanges) {
                                details += "${featureChangeLabel(change.name)}: " +
                                    "${featureChangeValue(change.expected)} → ${featureChangeValue(change.actual)}"
                            }
                            Text(
                                "${details.joinToString("\n")}\n\n" +
                                    stringResource(R.string.feature_external_changes_summary),
                            )
                        },
                    )
                },
            )
        }
        SettingsColumn(
            modifier = GroupModifier,
            content = buildList {
                add {
                    val umountSummary = when (uiState.kernelUmountStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                        "supported" -> stringResource(id = R.string.settings_kernel_umount_summary)
                        else -> stringResource(id = R.string.settings_kernel_umount_unknown)
                    }
                    val runtime = when (uiState.kernelUmountValue) {
                        0L -> stringResource(R.string.settings_kernel_umount_off)
                        null -> stringResource(R.string.settings_kernel_umount_value_unknown)
                        else -> stringResource(R.string.settings_kernel_umount_on)
                    }
                    val persisted = when (uiState.kernelUmountPersistValue) {
                        0L -> stringResource(R.string.settings_kernel_umount_off)
                        null -> stringResource(R.string.settings_kernel_umount_value_unknown)
                        else -> stringResource(R.string.settings_kernel_umount_on)
                    }
                    SettingsSwitch(
                        icon = Icons.Filled.LayersClear,
                        title = stringResource(id = R.string.settings_kernel_umount),
                        summary = "$umountSummary\n${stringResource(R.string.settings_kernel_umount_values, runtime, persisted)}",
                        enabled = canChangeKernelUmount(
                            uiState.kernelUmountStatus,
                            uiState.kernelUmountValue,
                            uiState.isKernelUmountWriting,
                        ),
                        checked = uiState.kernelUmountValue?.let { it != 0L } == true,
                        onCheckedChange = actions.onSetKernelUmountEnabled,
                    )
                }
                add {
                    SettingsSwitch(
                        icon = Icons.AutoMirrored.Filled.Rule,
                        title = stringResource(id = R.string.settings_umount_modules_default),
                        summary = stringResource(id = R.string.settings_umount_modules_default_summary),
                        checked = uiState.isDefaultUmountModules,
                        onCheckedChange = actions.onSetDefaultUmountModules,
                    )
                }
                if (uiState.kernelUmountValue?.let { it != 0L } == true) add {
                    SettingsItem(
                        headlineContent = {
                            Text(stringResource(R.string.umount_paths_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.umount_paths_summary))
                        },
                        leadingContent = { Icon(Icons.Filled.LayersClear, null) },
                        onClick = actions.onOpenUmountPaths,
                    )
                }
                add {
                    SettingsSwitch(
                        icon = Icons.Filled.PhonelinkLock,
                        title = stringResource(id = R.string.settings_finasu_hide),
                        summary = stringResource(id = R.string.settings_finasu_hide_summary),
                        checked = uiState.isBootHideEnabled,
                        onCheckedChange = actions.onSetBootHideEnabled,
                    )
                }
                add {
                    val mountViewFilterSummary = when (uiState.mountViewFilterStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(R.string.feature_status_managed_summary)
                        "unavailable" -> stringResource(R.string.settings_mount_view_filter_unavailable)
                        else -> stringResource(R.string.settings_mount_view_filter_summary)
                    }
                    SettingsSwitch(
                        icon = Icons.Rounded.VisibilityOff,
                        title = stringResource(R.string.settings_mount_view_filter),
                        summary = mountViewFilterSummary,
                        enabled = uiState.mountViewFilterStatus == "supported" &&
                            !uiState.isMountViewFilterWriting,
                        checked = uiState.isMountViewFilterEnabled,
                        onCheckedChange = actions.onSetMountViewFilterEnabled,
                    )
                }
                add {
                    val avcSpoofSummary = when (uiState.avcSpoofStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                        else -> stringResource(id = R.string.settings_avc_spoof_summary)
                    }
                    SettingsSwitch(
                        icon = Icons.Filled.Security,
                        title = stringResource(id = R.string.settings_avc_spoof),
                        summary = avcSpoofSummary,
                        enabled = uiState.avcSpoofStatus == "supported" && !uiState.isAvcSpoofWriting,
                        checked = uiState.isAvcSpoofEnabled,
                        onCheckedChange = actions.onSetAvcSpoofEnabled,
                    )
                }
                add {
                    val sulogSummary = when (uiState.sulogStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                        else -> stringResource(id = R.string.settings_sulog_summary)
                    }
                    SettingsSwitch(
                        icon = Icons.AutoMirrored.Filled.Article,
                        title = stringResource(id = R.string.settings_sulog),
                        summary = sulogSummary,
                        enabled = uiState.sulogStatus == "supported",
                        checked = uiState.isSulogEnabled,
                        onCheckedChange = actions.onSetSulogEnabled,
                    )
                }
            },
        )


        SettingsColumn(
            modifier = GroupModifier,
            content = listOf(
                {
                    SuiStatusItem(uiState, actions)
                },
                {
                    val folkMountStatus = uiState.folkMountStatus
                    val available = folkMountStatus != null && !uiState.folkMountReadError
                    val mode = folkMountStatus?.configuredMode
                    val modeItems = listOf(
                        stringResource(id = R.string.settings_folk_mount_mode_auto),
                        stringResource(id = R.string.settings_folk_mount_mode_builtin),
                        stringResource(id = R.string.settings_folk_mount_mode_metamodule),
                        stringResource(id = R.string.settings_folk_mount_mode_nomount),
                        stringResource(id = R.string.settings_folk_mount_mode_off),
                    )
                    val summary = when {
                        uiState.isFolkMountLoading ->
                            stringResource(id = R.string.settings_folk_mount_summary)

                        !available ->
                            stringResource(id = R.string.settings_folk_mount_unavailable_summary)

                        else -> {
                            val base = stringResource(
                                id = when (mode) {
                                    FolkMountMode.AUTO -> R.string.settings_folk_mount_mode_auto_summary
                                    FolkMountMode.BUILTIN -> R.string.settings_folk_mount_mode_builtin_summary
                                    FolkMountMode.METAMODULE -> R.string.settings_folk_mount_mode_metamodule_summary
                                    FolkMountMode.NOMOUNT -> R.string.settings_folk_mount_mode_nomount_summary
                                    FolkMountMode.OFF -> R.string.settings_folk_mount_mode_off_summary
                                    null -> R.string.settings_folk_mount_summary
                                }
                            )
                            val bootLine = when (folkMountStatus.bootProvider) {
                                FolkMountProvider.BUILTIN -> stringResource(
                                    id = R.string.settings_folk_mount_boot_provider,
                                    stringResource(id = R.string.settings_folk_mount_provider_builtin)
                                )

                                FolkMountProvider.METAMODULE -> stringResource(
                                    id = R.string.settings_folk_mount_boot_provider,
                                    stringResource(id = R.string.settings_folk_mount_provider_metamodule)
                                )

                                FolkMountProvider.NOMOUNT -> stringResource(
                                    id = R.string.settings_folk_mount_boot_provider,
                                    stringResource(id = R.string.settings_folk_mount_provider_nomount)
                                )

                                FolkMountProvider.NONE -> stringResource(
                                    id = R.string.settings_folk_mount_provider_none
                                )

                                null -> stringResource(id = R.string.settings_folk_mount_boot_provider_unknown)
                            }
                            val compatHint = when {
                                mode == FolkMountMode.BUILTIN && folkMountStatus.metamoduleEnabled ->
                                    stringResource(id = R.string.settings_folk_mount_metamodule_compat_hint)

                                mode == FolkMountMode.NOMOUNT &&
                                    folkMountStatus.bootProvider != null &&
                                    folkMountStatus.bootProvider != FolkMountProvider.NOMOUNT ->
                                    folkMountWarningText(folkMountStatus)
                                        ?: stringResource(
                                            id = R.string.settings_folk_mount_nomount_unavailable_hint
                                        )

                                else -> null
                            }
                            listOfNotNull(
                                base,
                                bootLine,
                                stringResource(id = R.string.settings_folk_mount_reboot_hint),
                                compatHint,
                            ).joinToString("\n")
                        }
                    }
                    SettingsDropdown(
                        icon = Icons.Filled.Layers,
                        title = stringResource(id = R.string.settings_folk_mount),
                        summary = summary,
                        items = if (available) modeItems else emptyList(),
                        enabled = available && !uiState.isFolkMountLoading && !uiState.isFolkMountWriting,
                        selectedIndex = mode?.ordinal ?: 0,
                        onItemSelected = { index ->
                            FolkMountMode.entries.getOrNull(index)?.let(actions.onSetFolkMountMode)
                        }
                    )
                },
                {
                    // NoMount is its own page: the row only reports the driver
                    // and injection state, never a success it did not observe.
                    val nomount = uiState.nomountStatus
                    val nomountSummary = when {
                        uiState.isNomountLoading -> stringResource(R.string.nomount_loading)
                        uiState.nomountReadError -> stringResource(R.string.nomount_read_error)
                        nomount == null -> stringResource(R.string.nomount_loading)
                        // Say why it is unusable and what to do, not just that it is.
                        !nomount.apiOk -> nomountUnavailableReason(nomount) ?: stringResource(
                            id = R.string.nomount_driver_unavailable,
                            stringResource(
                                id = when (nomount.driverState) {
                                    NomountDriverState.ABSENT -> R.string.nomount_driver_absent
                                    NomountDriverState.OUTDATED -> R.string.nomount_driver_outdated
                                    NomountDriverState.READY -> R.string.nomount_driver_ready
                                }
                            )
                        )
                        else -> stringResource(
                            id = R.string.nomount_rules_value,
                            nomount.rulesApplied,
                            nomount.rulesExpected,
                        )
                    }
                    SettingsItem(
                        headlineContent = { Text(stringResource(id = R.string.settings_nomount)) },
                        supportingContent = { Text(nomountSummary) },
                        leadingContent = { Icon(Icons.Filled.Layers, null) },
                        onClick = actions.onOpenNomount,
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                        },
                    )
                },
                {
                    // UTS View has enough configuration that a switch in the
                    // settings list would misrepresent it as a single toggle.
                    SettingsItem(
                        headlineContent = { Text(stringResource(id = R.string.settings_uts_view)) },
                        supportingContent = { Text(stringResource(id = R.string.settings_uts_view_summary)) },
                        leadingContent = { Icon(Icons.Rounded.TextFields, null) },
                        onClick = actions.onOpenUtsView,
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                        },
                    )
                },
                {
                    SettingsItem(
                        headlineContent = { Text(stringResource(id = R.string.settings_netisolate)) },
                        supportingContent = {
                            Text(stringResource(id = R.string.settings_netisolate_summary))
                        },
                        leadingContent = { Icon(Icons.Filled.WifiOff, null) },
                        onClick = actions.onOpenNetIsolate,
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                        },
                    )
                }
            )
        )
    }
}

@Composable
private fun featureChangeLabel(name: String): String = when (name) {
    "su_compat" -> stringResource(R.string.settings_sucompat)
    "kernel_umount" -> stringResource(R.string.settings_kernel_umount)
    "sulog" -> stringResource(R.string.settings_sulog)
    "adb_root" -> stringResource(R.string.settings_adb_root)
    "selinux_hide" -> stringResource(R.string.settings_selinux_hide)
    "avc_spoof" -> stringResource(R.string.settings_avc_spoof)
    "shell_su_adb_only" -> stringResource(R.string.settings_shell_su_adb_only)
    "mount_view_filter" -> stringResource(R.string.settings_mount_view_filter)
    else -> name
}

@Composable
private fun featureChangeValue(value: Long): String = stringResource(
    if (value == 0L) R.string.feature_external_value_off else R.string.feature_external_value_on,
)

@Composable
fun SecurityCategoryContent(uiState: SettingsUiState, actions: SettingsScreenActions) {
    val showSELinuxModeDialog = remember { mutableStateOf(false) }
    KsuIsValid {
        SettingsColumn(
            modifier = GroupModifier,
            content = listOf(
                {
                    val selinuxHideSummary = when (uiState.selinuxHideStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                        else -> stringResource(id = R.string.settings_selinux_hide_summary)
                    }
                    SettingsSwitch(
                        icon = Icons.Filled.Security,
                        title = stringResource(id = R.string.settings_selinux_hide),
                        summary = selinuxHideSummary,
                        enabled = uiState.selinuxHideStatus == "supported",
                        checked = uiState.isSelinuxHideEnabled,
                        onCheckedChange = actions.onSetSelinuxHideEnabled
                    )
                },
                {
                    val modeDisplay = when (uiState.selinuxMode) {
                        "Enforcing" -> stringResource(R.string.settings_selinux_mode_enforcing)
                        "Permissive" -> stringResource(R.string.settings_selinux_mode_permissive)
                        "Disabled" -> stringResource(R.string.selinux_status_disabled)
                        else -> stringResource(R.string.selinux_status_unknown)
                    }
                    val modeTitle = stringResource(R.string.settings_selinux_mode)
                    SettingsItem(
                        onClick = { showSELinuxModeDialog.value = true },
                        enabled = !uiState.isSELinuxModeWriting,
                        headlineContent = { Text(modeTitle) },
                        supportingContent = {
                            Text(stringResource(R.string.settings_selinux_current_mode, modeDisplay))
                        },
                        leadingContent = { Icon(Icons.Filled.Lock, modeTitle) },
                        trailingContent = {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                        },
                    )
                },
                {
                    val adbRootSummary = when (uiState.adbRootStatus) {
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                        else -> stringResource(id = R.string.settings_adb_root_summary)
                    }
                    SettingsSwitch(
                        icon = Icons.Filled.Adb,
                        title = stringResource(id = R.string.settings_adb_root),
                        summary = adbRootSummary,
                        enabled = uiState.adbRootStatus == "supported",
                        checked = uiState.isAdbRootEnabled,
                        onCheckedChange = actions.onSetAdbRootEnabled
                    )
                },
                {
                    val summary = when (uiState.shellSuAdbOnlyStatus) {
                        "unsupported" -> stringResource(R.string.feature_status_unsupported_summary)
                        "managed" -> stringResource(R.string.feature_status_managed_summary)
                        "forced" -> stringResource(R.string.feature_status_forced_summary)
                        else -> stringResource(R.string.settings_shell_su_adb_only_summary)
                    }
                    SettingsSwitch(
                        icon = Icons.Filled.VerifiedUser,
                        title = stringResource(R.string.settings_shell_su_adb_only),
                        summary = summary,
                        enabled = uiState.shellSuAdbOnlyStatus == "supported",
                        checked = uiState.isShellSuAdbOnlyEnabled,
                        onCheckedChange = actions.onSetShellSuAdbOnlyEnabled
                    )
                }
            )
        )
    }

    SELinuxModeDialog(
        visible = showSELinuxModeDialog,
        currentMode = uiState.selinuxMode,
        onDismiss = { showSELinuxModeDialog.value = false },
        onConfirm = actions.onSetSELinuxMode,
    )
}
