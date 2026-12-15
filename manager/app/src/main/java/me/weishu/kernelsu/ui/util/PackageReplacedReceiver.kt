package me.weishu.kernelsu.ui.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.weishu.kernelsu.data.autoreinstall.AutoReinstall

/**
 * A package update resets enabled component states to the manifest defaults, so the launcher would
 * show the default icon until the manager is opened. Restore the saved alias before the user taps.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        LauncherIconUtils.applySaved(context.applicationContext)
        // Keep the /data/adb APK copy in sync with the updated manager.
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch { AutoReinstall.refreshAfterUpdate(appContext) }
    }
}
