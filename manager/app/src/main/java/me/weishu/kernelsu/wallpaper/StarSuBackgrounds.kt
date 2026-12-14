package me.weishu.kernelsu.wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * Built-in StarSU per-page backgrounds, seeded once on first launch:
 * every page (home, superuser, module, plugin/terminal slot, settings)
 * uses the same black-and-white starry sky, matching the dark cards. Seeding never overwrites a wallpaper the user
 * already configured, and the images can be replaced per page afterwards
 * in the wallpaper settings (which also adapts luminance/scrim for
 * readability on light and dark photos).
 */
object StarSuBackgrounds {

    private const val TAG = "StarSuBackgrounds"
    private const val PREFS = "starsu_backgrounds"
    private const val KEY_SEEDED = "seeded_v1"

    private val pageAssets = listOf(
        WallpaperConfig.PAGE_HOME to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_SUPERUSER to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_MODULE to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_PLUGIN to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_SETTINGS to "starsu-bg/bg_starry.jpg",
    )

    suspend fun seedIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SEEDED, false)) return
        // Respect any existing wallpaper configuration.
        val alreadyConfigured = WallpaperConfig.enabled ||
            listOf(
                WallpaperConfig.homeBackgroundUri,
                WallpaperConfig.pluginBackgroundUri,
                WallpaperConfig.superuserBackgroundUri,
                WallpaperConfig.moduleBackgroundUri,
                WallpaperConfig.settingsBackgroundUri,
            ).any { !it.isNullOrEmpty() }
        prefs.edit().putBoolean(KEY_SEEDED, true).apply()
        if (alreadyConfigured) return
        runCatching {
            for ((page, asset) in pageAssets) {
                val staged = File(context.cacheDir, "starsu-bg-$page.jpg")
                context.assets.open(asset).use { input ->
                    staged.outputStream().use { input.copyTo(it) }
                }
                WallpaperManager.savePageBackground(context, page, Uri.fromFile(staged))
                staged.delete()
            }
            Log.i(TAG, "seeded default per-page backgrounds")
        }.onFailure { Log.w(TAG, "seeding backgrounds failed", it) }
    }
}
