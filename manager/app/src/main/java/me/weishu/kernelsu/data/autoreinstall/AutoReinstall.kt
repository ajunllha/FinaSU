package me.weishu.kernelsu.data.autoreinstall

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.ui.util.awaitRootShell
import java.io.File
import java.security.MessageDigest

/**
 * Listener-triggered self-reinstall ("auto reinstall") for the manager.
 *
 * Everything the feature needs at trigger time is deployed to
 * [DEPLOY_DIR] under /data/adb, which survives the manager being
 * uninstalled: a copy of the manager APK (plus splits), the listener
 * helper script and its configuration. The helper runs as root,
 * independent of the manager process, watches the configured triggers
 * (volume keys, foreground package, new gallery image) and, on a
 * trigger, optionally runs a user script with feeding parameters,
 * backs up manager data, uninstalls the manager, installs the APK
 * from /data/adb again and relaunches it.
 *
 * A boot script in /data/adb/service.d restarts the listener after
 * reboot while the feature is enabled.
 */
object AutoReinstall {

    private const val TAG = "AutoReinstall"

    /** Serializes apply() so app-start ensureRunning and settings toggles
     *  cannot kill each other's listener / pid files mid-deploy. */
    private val applyMutex = Mutex()

    /** Human-readable stage of the last apply() failure, for the UI toast. */
    @Volatile
    var lastFailureStage: String? = null
        private set
    const val DEFAULT_DEPLOY_PATH = "/data/adb"

    /** Directory that holds the APK copy, listener, config and backup. */
    fun deployDir(config: Config): String {
        val base = config.deployPath.trim().trimEnd('/')
        return if (base.endsWith("/starsu")) base else "$base/starsu"
    }

    /** Only root-accessible absolute paths under /data are accepted. */
    fun isValidDeployPath(path: String): Boolean {
        val p = path.trim()
        return p.startsWith("/data/") && !p.contains("..") &&
            p.none { it.isWhitespace() || it == '\'' || it == '"' || it == ';' || it == '&' || it == '|' || it == '$' || it == '`' }
    }
    private const val BOOT_SCRIPT = "/data/adb/service.d/starsu-listener.sh"
    private const val PREFS = "auto_reinstall"

    data class Config(
        val enabled: Boolean = false,
        val triggerVolume: Boolean = false,
        val volumeKey: String = "both",
        val triggerForeground: Boolean = false,
        val targetPackage: String = "",
        val triggerGallery: Boolean = false,
        val galleryDir: String = "/sdcard/DCIM/Camera",
        val scriptDir: String = "/sdcard/scripts",
        val selectedScript: String = "",
        val feedMode: String = "none",
        val feedText: String = "",
        val feedArgs: String = "",
        val feedDelaySeconds: Int = 0,
        val apkUrl: String = "",
        val apkLocalPath: String = "",
        val apkSha256: String = "",
        val cooldownSeconds: Int = 60,
        val deployPath: String = DEFAULT_DEPLOY_PATH,
        val triggerAction: String = "reinstall",
        val customCommand: String = "",
        // High-customization trigger tuning (all selectable in settings).
        val volumePressCount: Int = 1,
        val volumePressWindowMs: Int = 1500,
        val volumeLongPressSeconds: Int = 0,
        val triggerDelaySeconds: Int = 0,
        val conditionMode: String = "any",
        val actionChain: String = "reinstall",
        /** Contacts gate: exact display name required, empty = off. */
        val contactName: String = "",
    )

    fun load(context: Context): Config {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Config(
            enabled = p.getBoolean("enabled", false),
            triggerVolume = p.getBoolean("trigger_volume", false),
            volumeKey = p.getString("volume_key", "both") ?: "both",
            triggerForeground = p.getBoolean("trigger_foreground", false),
            targetPackage = p.getString("target_package", "") ?: "",
            triggerGallery = p.getBoolean("trigger_gallery", false),
            galleryDir = p.getString("gallery_dir", "/sdcard/DCIM/Camera") ?: "/sdcard/DCIM/Camera",
            scriptDir = p.getString("script_dir", "/sdcard/scripts") ?: "/sdcard/scripts",
            selectedScript = p.getString("selected_script", "") ?: "",
            feedMode = p.getString("feed_mode", "none") ?: "none",
            feedText = p.getString("feed_text", "") ?: "",
            feedArgs = p.getString("feed_args", "") ?: "",
            feedDelaySeconds = p.getInt("feed_delay", 0),
            apkUrl = p.getString("apk_url", "") ?: "",
            apkLocalPath = p.getString("apk_local_path", "") ?: "",
            apkSha256 = p.getString("apk_sha256", "") ?: "",
            cooldownSeconds = p.getInt("cooldown", 60),
            deployPath = p.getString("deploy_path", DEFAULT_DEPLOY_PATH) ?: DEFAULT_DEPLOY_PATH,
            triggerAction = p.getString("trigger_action", "reinstall") ?: "reinstall",
            customCommand = p.getString("custom_command", "") ?: "",
            volumePressCount = p.getInt("volume_press_count", 1),
            volumePressWindowMs = p.getInt("volume_press_window_ms", 1500),
            volumeLongPressSeconds = p.getInt("volume_long_press_seconds", 0),
            triggerDelaySeconds = p.getInt("trigger_delay_seconds", 0),
            conditionMode = p.getString("condition_mode", "any") ?: "any",
            actionChain = p.getString("action_chain", null)
                ?: (p.getString("trigger_action", "reinstall") ?: "reinstall"),
            contactName = p.getString("contact_name", "") ?: "",
        )
    }

    fun save(context: Context, config: Config) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", config.enabled)
            .putBoolean("trigger_volume", config.triggerVolume)
            .putString("volume_key", config.volumeKey)
            .putBoolean("trigger_foreground", config.triggerForeground)
            .putString("target_package", config.targetPackage)
            .putBoolean("trigger_gallery", config.triggerGallery)
            .putString("gallery_dir", config.galleryDir)
            .putString("script_dir", config.scriptDir)
            .putString("selected_script", config.selectedScript)
            .putString("feed_mode", config.feedMode)
            .putString("feed_text", config.feedText)
            .putString("feed_args", config.feedArgs)
            .putInt("feed_delay", config.feedDelaySeconds)
            .putString("apk_url", config.apkUrl)
            .putString("apk_local_path", config.apkLocalPath)
            .putString("apk_sha256", config.apkSha256)
            .putInt("cooldown", config.cooldownSeconds)
            .putString("deploy_path", config.deployPath)
            .putString("trigger_action", config.triggerAction)
            .putString("custom_command", config.customCommand)
            .putInt("volume_press_count", config.volumePressCount.coerceIn(1, 10))
            .putInt("volume_press_window_ms", config.volumePressWindowMs.coerceIn(300, 10000))
            .putInt("volume_long_press_seconds", config.volumeLongPressSeconds.coerceIn(0, 30))
            .putInt("trigger_delay_seconds", config.triggerDelaySeconds.coerceIn(0, 3600))
            .putString("condition_mode", config.conditionMode)
            .putString("action_chain", config.actionChain)
            .putString("contact_name", config.contactName.trim())
            .apply()
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    private fun configScript(context: Context, config: Config, deployId: String): String {
        fun q(v: String) = shellQuote(v)
        fun b(v: Boolean) = if (v) "1" else "0"
        return buildString {
            appendLine("TRIGGER_ACTION=${q(config.triggerAction)}")
            appendLine("CUSTOM_COMMAND=${q(config.customCommand)}")
            appendLine("MANAGER_PACKAGE=${q(context.packageName)}")
            appendLine("ENABLED=${b(config.enabled)}")
            appendLine("TRIGGER_VOLUME=${b(config.triggerVolume)}")
            appendLine("VOLUME_KEY=${q(config.volumeKey)}")
            appendLine("TRIGGER_FOREGROUND=${b(config.triggerForeground)}")
            appendLine("TARGET_PACKAGE=${q(config.targetPackage.trim())}")
            appendLine("TRIGGER_GALLERY=${b(config.triggerGallery)}")
            appendLine("GALLERY_DIR=${q(config.galleryDir.trim())}")
            appendLine("SCRIPT_DIR=${q(config.scriptDir.trim())}")
            appendLine("SELECTED_SCRIPT=${q(config.selectedScript.trim())}")
            appendLine("FEED_MODE=${q(config.feedMode)}")
            appendLine("FEED_TEXT=${q(config.feedText)}")
            appendLine("FEED_ARGS=${q(config.feedArgs)}")
            appendLine("FEED_DELAY=${config.feedDelaySeconds.coerceAtLeast(0)}")
            appendLine("APK_URL=${q(config.apkUrl.trim())}")
            appendLine("APK_LOCAL_PATH=${q(config.apkLocalPath.trim())}")
            appendLine("APK_SHA256=${q(config.apkSha256.trim().lowercase())}")
            appendLine("COOLDOWN_SECONDS=${config.cooldownSeconds.coerceAtLeast(0)}")
            appendLine("VOLUME_PRESS_COUNT=${config.volumePressCount.coerceIn(1, 10)}")
            appendLine("VOLUME_PRESS_WINDOW_MS=${config.volumePressWindowMs.coerceIn(300, 10000)}")
            appendLine("VOLUME_LONG_PRESS_SECONDS=${config.volumeLongPressSeconds.coerceIn(0, 30)}")
            appendLine("TRIGGER_DELAY_SECONDS=${config.triggerDelaySeconds.coerceIn(0, 3600)}")
            appendLine("CONDITION_MODE=${q(config.conditionMode)}")
            appendLine("ACTION_CHAIN=${q(config.actionChain.ifBlank { config.triggerAction })}")
            appendLine("CONTACT_NAME=${q(config.contactName.trim())}")
            appendLine("STARSU_DEPLOY_ID=${q(deployId)}")
            appendLine("POLL_SECONDS=1")
        }
    }


    /** Fingerprint of everything deployed: app version + listener
     *  template + effective config + APK size. ensureRunning compares
     *  it with the deployed script so an app update redeploys instead
     *  of leaving the old listener running old code/APK. */
    private fun deployId(context: Context, config: Config, template: String): String {
        val version = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            pi.longVersionCode.toString() + "/" + (pi.versionName ?: "")
        }.getOrDefault("?")
        val apkSize = runCatching { File(context.applicationInfo.sourceDir).length() }.getOrDefault(-1L)
        val raw = version + "|" + apkSize + "|" + template + "|" + config.toString()
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun expectedDeployId(context: Context, config: Config): String? = runCatching {
        val template = context.assets.open("starsu/listener.sh")
            .bufferedReader().use { it.readText() }
        deployId(context, config, template)
    }.getOrNull()

    /** Deployed script's STARSU_DEPLOY_ID, or null if unreadable. */
    private suspend fun deployedDeployId(config: Config): String? = withContext(Dispatchers.IO) {
        runCatching {
            val stdout = ArrayList<String>()
            val result = awaitRootShell().newJob()
                .add("grep -m1 '^STARSU_DEPLOY_ID=' ${deployDir(config)}/listener.sh 2>/dev/null; true")
                .to(stdout, ArrayList()).exec()
            if (!result.isSuccess) null
            else stdout.firstOrNull()?.substringAfter('=', "")?.trim()?.trim('\'')?.ifBlank { null }
        }.getOrNull()
    }

    private fun bootScript(deployDir: String) = """
        #!/system/bin/sh
        # StarSU auto-reinstall listener: restart after boot while enabled.
        BASE_DIR="$deployDir"
        [ -f "${'$'}BASE_DIR/listener.sh" ] || exit 0
        grep -q '^ENABLED=1' "${'$'}BASE_DIR/listener.sh" || exit 0
        # Wait for /sdcard to be ready for gallery/script triggers.
        for i in 1 2 3 4 5 6 7 8 9 10; do
            [ -d /sdcard/DCIM ] && break
            sleep 3
        done
        setsid sh "${'$'}BASE_DIR/listener.sh" </dev/null >/dev/null 2>&1 &
    """.trimIndent() + "\n"

    private suspend fun runRoot(command: String, stage: String): Boolean =
        withContext(Dispatchers.IO) {
            val stdout = ArrayList<String>()
            val stderr = ArrayList<String>()
            // NOTE: never put `exit` in these commands: runRoot uses
            // libsu's persistent root shell, so `exit` terminates the
            // whole shell session and the job is reported as failed
            // even when the command itself succeeded.
            val result = awaitRootShell().newJob().add(command).to(stdout, stderr).exec()
            if (!result.isSuccess) {
                lastFailureStage = stage
                Log.w(
                    TAG,
                    "root command failed at stage [$stage]: " +
                        "stderr=${stderr.joinToString("\n")} " +
                        "stdout=${stdout.joinToString("\n")}"
                )
            }
            result.isSuccess
        }

    /**
     * Deploy APK copy + listener + config to /data/adb and (re)start or
     * stop the listener according to [config]. Returns true on success.
     * Safe to call after every manager update to refresh the APK copy.
     */
    suspend fun apply(context: Context, config: Config): Boolean = applyMutex.withLock {
        lastFailureStage = null
        withContext(Dispatchers.IO) {
        if (!isValidDeployPath(config.deployPath)) {
            Log.w(TAG, "invalid deploy path: ${config.deployPath}")
            return@withContext false
        }
        val deployDir = deployDir(config)
        runCatching {
            val staging = File(context.cacheDir, "starsu-deploy").apply {
                deleteRecursively()
                mkdirs()
            }
            val template = context.assets.open("starsu/listener.sh")
                .bufferedReader().use { it.readText() }
            File(staging, "listener.sh").writeText(
                template.replace(
                    "# __STARSU_CONFIG__",
                    configScript(context, config, deployId(context, config, template))
                )
            )
            File(staging, "boot.sh").writeText(bootScript(deployDir))

            val appInfo = context.applicationInfo
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val previousDir = prefs.getString("last_deploy_dir", null)
            if (previousDir != null && previousDir != deployDir) {
                runRoot(
                    "kill_tree() { for c in \$(pgrep -P \$1 2>/dev/null); do kill_tree \$c; done; kill \$1 2>/dev/null; }; " +
                    "[ -f /data/local/tmp/.starsu/listener.pid ] && kill_tree \$(cat /data/local/tmp/.starsu/listener.pid) 2>/dev/null; true",
                    "旧目录清理"
                )
            }
            prefs.edit().putString("last_deploy_dir", deployDir).apply()
            val commands = StringBuilder()
            commands.append("mkdir -p $deployDir /data/adb/service.d && ")
            commands.append("cp ${shellQuote(staging.absolutePath)}/listener.sh $deployDir/listener.sh && ")
            commands.append("cp ${shellQuote(staging.absolutePath)}/boot.sh $BOOT_SCRIPT && ")
            // Keep the deployed APK in sync with the installed manager.
            commands.append("cp ${shellQuote(appInfo.sourceDir)} $deployDir/manager.apk && ")
            commands.append("rm -f $deployDir/split_*.apk && ")
            appInfo.splitSourceDirs?.forEachIndexed { index, split ->
                commands.append("cp ${shellQuote(split)} $deployDir/split_$index.apk && ")
            }
            commands.append("chmod 700 $deployDir/listener.sh $BOOT_SCRIPT && ")
            commands.append("chmod 600 $deployDir/manager.apk && ")
            // Stop any previous listener (and its volume watcher).
            commands.append(
                // Kill previous listener + watcher by pid file only
                    // (never pkill -f: it matches this shell's own
                    // command line and kills the deploy before the new
                    // listener is started). pkill -P reaps their
                    // getevent children by parent pid.
                    "kill_tree() { for c in \$(pgrep -P \$1 2>/dev/null); do kill_tree \$c; done; kill \$1 2>/dev/null; }; " +
                    "for f in .volume_watcher.pid .side_channel.pid listener.pid; do " +
                    "[ -f /data/local/tmp/.starsu/\$f ] && { p=\$(cat /data/local/tmp/.starsu/\$f); " +
                    "case \$p in ''|*[!0-9]*) p= ;; esac; " +
                    "if [ -n \"\$p\" ] && tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null | grep -q listener.sh; " +
                    "then kill_tree \$p; fi; }; done; " +
                    // Clear residual locks/state from a killed listener so
                    // the next trigger is not skipped as "in progress".
                    // Keep .trigger_status across redeploys as
                    // evidence, but clear .last_trigger: a stale
                    // cooldown from a previous run/deploy must never
                    // block the first trigger after (re)starting the
                    // listener (device: volume-level detected, then
                    // cooldown, never uninstalled).
                    "rm -rf /data/local/tmp/.starsu/.reinstall.lock /data/local/tmp/.starsu/.reinstall.lockfile " +
                    "/data/local/tmp/.starsu/listener.pid /data/local/tmp/.starsu/.volume_watcher.pid " +
                    "/data/local/tmp/.starsu/.side_channel.pid /data/local/tmp/.starsu/.volume_levels " +
                    "/data/local/tmp/.starsu/.volume_event /data/local/tmp/.starsu/.volume_event.read " +
                    "/data/local/tmp/.starsu/.last_trigger /data/local/tmp/.starsu/.last_reinstall " +
                    "/data/local/tmp/.starsu/.watcher_first_event; true"
            )
            if (!runRoot(commands.toString(), "部署文件复制")) return@runCatching false
            if (config.enabled) {
                prefs.edit().putBoolean("deployed", true).apply()
                // Start detached, then verify the listener actually stayed
                // alive (pid file written + process exists) so a failed
                // start surfaces as apply()=false instead of silently
                // leaving the switch on with no listener running.
                // No `exit` here (see runRoot): use a status variable
                // and let the final test set the job's exit code. Also
                // verify the pid really is listener.sh, not a reused pid.
                runRoot(
                    // has_event_src: true if any descendant of $1 runs
                    // getevent (or the evdev dd fallback). Checking the
                    // watcher's own process tree avoids the old global
                    // /proc grep false positive (any unrelated getevent
                    // on the system used to pass verification).
                    "has_event_src() { for c in \$(pgrep -P \$1 2>/dev/null); do " +
                        "if tr '\\0' ' ' < /proc/\$c/cmdline 2>/dev/null | grep -Eq '[g]etevent -l|[d]d if=/dev/input'; " +
                        "then return 0; fi; has_event_src \$c && return 0; done; return 1; }; " +
                        // status_ok: trigger_status is kept across
                        // redeploys, so freshness is proven by the
                        // listener pid embedded in this run's
                        // watcher-started / side-channel status line.
                        // The side channel alone is a valid trigger
                        // path even if getevent is dead on this ROM.
                        "status_ok() { grep -Eq \"(watcher-started|side-channel) pid=\$1( |\$)\" " +
                        "/data/local/tmp/.starsu/.trigger_status 2>/dev/null; }; " +
                        "setsid sh $deployDir/listener.sh </dev/null >/dev/null 2>&1 & " +
                        "ok=1; for i in 1 2 3 4 5; do sleep 1; " +
                        "p=\$(cat /data/local/tmp/.starsu/listener.pid 2>/dev/null); " +
                        "w=\$(cat /data/local/tmp/.starsu/.volume_watcher.pid 2>/dev/null); " +
                        "if [ -n \"\$p\" ] && kill -0 \"\$p\" 2>/dev/null && " +
                        "tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null | grep -q listener.sh; " +
                        "then " +
                        "if [ \"${if (config.triggerVolume) 1 else 0}\" = 1 ]; then " +
                        "if [ -n \"\$w\" ] && kill -0 \"\$w\" 2>/dev/null && { has_event_src \$w || { [ \$i -ge 3 ] && status_ok \$p; }; }; " +
                        "then ok=0; break; fi; " +
                        "else ok=0; break; fi; " +
                        "fi; done; [ \$ok -eq 0 ]",
                    if (config.triggerVolume) "监听启动校验（音量监听进程）" else "监听启动校验"
                )
            } else {
                // Switch off: stop listener (done above) and remove the
                // deployment + boot script + residual state entirely.
                prefs.edit().putBoolean("deployed", false).apply()
                runRoot(
                    "rm -f $BOOT_SCRIPT; rm -rf $deployDir " +
                        "/data/local/tmp/.starsu/.reinstall.lock /data/local/tmp/.starsu/.reinstall.lockfile " +
                        "/data/local/tmp/.starsu/listener.pid /data/local/tmp/.starsu/.volume_watcher.pid " +
                        "/data/local/tmp/.starsu/.volume_event /data/local/tmp/.starsu/.volume_event.read " +
                        "/data/local/tmp/.starsu/.last_trigger /data/local/tmp/.starsu/.last_reinstall /data/local/tmp/.starsu/.trigger_status " +
                        "/data/local/tmp/.starsu/.reinstall_pending /data/local/tmp/.starsu/.worker_heartbeat; true",
                    "停止清理"
                )
            }
        }.onFailure {
            if (lastFailureStage == null) lastFailureStage = "部署准备"
            Log.w(TAG, "apply failed", it)
        }.getOrDefault(false)
        }
    }

    /**
     * Called on every app start. After an uninstall+reinstall cycle the
     * listener process is dead and lock/pid state may be stale while the
     * saved switch is still on, so redeploy script+APK and restart the
     * listener (apply kills the old process and clears residual locks).
     * If the switch is off but a deployment exists, stop and clean it.
     */
    suspend fun ensureRunning(context: Context) {
        val config = load(context)
        val deployed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("deployed", false)
        if (!config.enabled && !deployed) return
        if (config.enabled && deployed && listenerAlive() &&
            expectedDeployId(context, config) != null &&
            expectedDeployId(context, config) == deployedDeployId(config)
        ) {
            // Do not kill+redeploy a live listener on every app
            // start: apply() clears .volume_event/.last_trigger and
            // restarts the watcher, so a press landing in that
            // window is lost and the status evidence resets to a
            // fresh watcher-started/first-event with no trigger.
            // Settings changes go through apply() explicitly; a
            // manager update changes the deploy id, so the check
            // above falls through to apply() and redeploys the new
            // script+APK instead of running the old listener.
            return
        }
        apply(context, config)
    }

    /** True when the deployed listener process is still running. */
    private suspend fun listenerAlive(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val stdout = ArrayList<String>()
            val result = awaitRootShell().newJob()
                .add(
                    "p=\$(cat /data/local/tmp/.starsu/listener.pid 2>/dev/null); " +
                        "[ -n \"\$p\" ] && kill -0 \"\$p\" 2>/dev/null && " +
                        "tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null | grep -q listener.sh"
                )
                .to(stdout, ArrayList()).exec()
            result.isSuccess
        }.getOrDefault(false)
    }

    /** Last trigger status recorded by the listener, for settings UI. */
    suspend fun triggerStatus(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val stdout = ArrayList<String>()
            val result = awaitRootShell().newJob()
                .add("cat /data/local/tmp/.starsu/.trigger_status 2>/dev/null; true")
                .to(stdout, ArrayList()).exec()
            if (result.isSuccess) {
                stdout.map { it.trim() }.filter { it.isNotEmpty() }
                    .takeLast(6).joinToString(" | ").ifBlank { null }
            } else null
        }.getOrNull()
    }

    /** Refresh the deployed APK copy after a manager update, if enabled. */
    suspend fun refreshAfterUpdate(context: Context) {
        val config = load(context)
        if (config.enabled) apply(context, config)
    }
}
