package me.weishu.kernelsu.wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * Built-in StarSU backgrounds: one chosen image applies to ALL
 * pages (starry sky or one of the owner's photos), selectable in
 * settings -> 功能 -> 背景图. Seeded once; v3 migrates existing
 * installs from home-only photo to the chosen image on every page.
 */
object StarSuBackgrounds {

    private const val TAG = "StarSuBackgrounds"
    private const val PREFS = "starsu_backgrounds"
    private const val KEY_SEEDED = "seeded_v1"
    private const val KEY_SEEDED_V2 = "seeded_v2_home_photo"
    private const val KEY_SEEDED_V3 = "seeded_v3_all_pages"
    private const val KEY_SEEDED_V4 = "seeded_v4_no_blue_hair"

    /** Switchable backgrounds, applied to every page. */
    val options = listOf(
        "星空" to "starsu-bg/bg_starry.jpg",
        "窗边背影" to "starsu-bg/bg_home.jpg",
        "夜晚抱膝" to "starsu-bg/bg_home3.jpg",
    )
    private const val KEY_BG_INDEX = "bg_index"
    private const val KEY_HOME_INDEX = "home_bg_index" // pre-v3, home only

    private val allPages = listOf(
        WallpaperConfig.PAGE_HOME,
        WallpaperConfig.PAGE_SUPERUSER,
        WallpaperConfig.PAGE_MODULE,
        WallpaperConfig.PAGE_PLUGIN,
        WallpaperConfig.PAGE_SETTINGS,
    )

    fun currentIndex(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Old list (pre-v4): 0 星空 / 1 窗边背影 / 2 蓝色长发 / 3 夜晚抱膝.
        // 蓝色长发 was removed: migrate its users to 窗边背影, and
        // shift 夜晚抱膝 3 -> 2. Old home-only list (pre-v3):
        // 0 窗边背影 / 1 蓝色长发 / 2 夜晚抱膝.
        if (prefs.getBoolean(KEY_SEEDED_V4, false)) {
            // Already on the new 3-item list; stored index is current.
            return prefs.getInt(KEY_BG_INDEX, 1).coerceIn(0, options.lastIndex)
        }
        val index = if (prefs.contains(KEY_BG_INDEX)) {
            when (prefs.getInt(KEY_BG_INDEX, 1)) {
                0 -> 0
                3 -> 2
                else -> 1 // 窗边背影, and removed 蓝色长发
            }
        } else {
            when (prefs.getInt(KEY_HOME_INDEX, 0)) {
                2 -> 2 // 夜晚抱膝
                else -> 1 // 窗边背影, and removed 蓝色长发
            }
        }
        return index.coerceIn(0, options.lastIndex)
    }

    /** Apply the chosen background to every page. */
    suspend fun applyBackground(context: Context, index: Int) {
        val safe = index.coerceIn(0, options.lastIndex)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_BG_INDEX, safe)
            .putBoolean(KEY_SEEDED, true).putBoolean(KEY_SEEDED_V2, true)
            .putBoolean(KEY_SEEDED_V3, true).putBoolean(KEY_SEEDED_V4, true).apply()
        runCatching {
            for (page in allPages) {
                val staged = File(context.cacheDir, "starsu-bg-$page.jpg")
                context.assets.open(options[safe].second).use { input ->
                    staged.outputStream().use { input.copyTo(it) }
                }
                WallpaperManager.savePageBackground(context, page, Uri.fromFile(staged))
                staged.delete()
            }
        }.onFailure { Log.w(TAG, "applying background failed", it) }
    }

    suspend fun seedIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SEEDED_V4, false)) return
        if (prefs.getBoolean(KEY_SEEDED_V3, false)) {
            // v4: 蓝色长发 removed. Re-apply the migrated choice so
            // installs still showing it move to 窗边背影 on all pages.
            applyBackground(context, currentIndex(context))
            Log.i(TAG, "migrated background, blue-hair removed (v4)")
            return
        }
        if (prefs.getBoolean(KEY_SEEDED, false) || prefs.getBoolean(KEY_SEEDED_V2, false)) {
            // Existing install: the previously chosen home photo
            // (or starry sky) now applies to every page.
            applyBackground(context, currentIndex(context))
            Log.i(TAG, "migrated background to all pages (v3)")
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
        prefs.edit().putBoolean(KEY_SEEDED, true).putBoolean(KEY_SEEDED_V2, true)
            .putBoolean(KEY_SEEDED_V3, true).putBoolean(KEY_SEEDED_V4, true).apply()
        if (alreadyConfigured) return
        applyBackground(context, currentIndex(context))
        Log.i(TAG, "seeded default background on all pages")
    }
}
