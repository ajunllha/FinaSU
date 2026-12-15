package me.weishu.kernelsu.wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * Built-in StarSU per-page backgrounds: the home page uses the
 * owner's photo, every other page keeps the black-and-white starry
 * sky. Seeded once (v2 re-seeds only the home page so existing
 * installs pick up the photo); images can be replaced per page
 * afterwards in the wallpaper settings.
 */
object StarSuBackgrounds {

    private const val TAG = "StarSuBackgrounds"
    private const val PREFS = "starsu_backgrounds"
    private const val KEY_SEEDED = "seeded_v1"
    private const val KEY_SEEDED_V2 = "seeded_v2_home_photo"

    private val pageAssets = listOf(
        WallpaperConfig.PAGE_HOME to "starsu-bg/bg_home.jpg",
        WallpaperConfig.PAGE_SUPERUSER to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_MODULE to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_PLUGIN to "starsu-bg/bg_starry.jpg",
        WallpaperConfig.PAGE_SETTINGS to "starsu-bg/bg_starry.jpg",
    )

    suspend fun seedIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SEEDED_V2, false)) return
        if (prefs.getBoolean(KEY_SEEDED, false)) {
            // Existing install: only the home page changes to the
            // photo; other pages keep their starry background.
            prefs.edit().putBoolean(KEY_SEEDED_V2, true).apply()
            runCatching {
                val staged = File(context.cacheDir, "starsu-bg-home.jpg")
                context.assets.open("starsu-bg/bg_home.jpg").use { input ->
                    staged.outputStream().use { input.copyTo(it) }
                }
                WallpaperManager.savePageBackground(context, WallpaperConfig.PAGE_HOME, Uri.fromFile(staged))
                staged.delete()
                Log.i(TAG, "seeded home photo background (v2)")
            }.onFailure { Log.w(TAG, "seeding home photo failed", it) }
            return
        }
        // Respect any existing wallpaper configuration.
        val alreadyConfigured = WallpaperConfig.enabled ||
            listOf(
                WallpaperConfig.homeBackgroundUri,
                WallpaperConfig.pluginBackgroundUri,
                WallpaperConfig.superuserBackgroundUri,
                WallpaperConfig.moduleBackgroundUri,
                WallpaperConfig.settingsBackgroundUri,
            ).any { !it.isNullOrEmpty() }
        prefs.edit().putBoolean(KEY_SEEDED, true).putBoolean(KEY_SEEDED_V2, true).apply()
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
