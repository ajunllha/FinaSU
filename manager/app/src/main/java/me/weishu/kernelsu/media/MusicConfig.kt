package me.weishu.kernelsu.media

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

object MusicConfig {
    private const val PREFS_NAME = "music_settings"
    private const val KEY_MUSIC_ENABLED = "music_enabled"
    private const val KEY_MUSIC_FILENAME = "music_filename"
    private const val KEY_AUTO_PLAY = "auto_play"
    private const val KEY_LOOPING_ENABLED = "looping_enabled"
    private const val KEY_VOLUME = "volume"
    private const val KEY_ENTRY_TRACK = "entry_track"
    private const val KEY_LAST_TRACK = "last_track"
    private const val KEY_PROGRESS_PREFIX = "progress:"

    /** Entry-track selection values: null = default playlist/custom file. */
    const val ENTRY_BUILTIN_PREFIX = "builtin:"
    const val ENTRY_IMPORTED_PREFIX = "imported:"
    private const val TAG = "MusicConfig"

    var isMusicEnabled: Boolean by mutableStateOf(false)
        private set
        
    var musicFilename: String? by mutableStateOf(null)
        private set

    var isAutoPlayEnabled: Boolean by mutableStateOf(false)
        private set

    var isLoopingEnabled: Boolean by mutableStateOf(false)
        private set

    var volume: Float by mutableFloatStateOf(1.0f)
        private set

    /**
     * Song played on entering the app, chosen in Settings:
     * null (default), "builtin:<asset name>" or "imported:<file name>".
     */
    var entryTrack: String? by mutableStateOf(null)
        private set

    fun setMusicEnabledState(enabled: Boolean) {
        isMusicEnabled = enabled
    }

    fun setAutoPlayEnabledState(enabled: Boolean) {
        isAutoPlayEnabled = enabled
    }

    fun setLoopingEnabledState(enabled: Boolean) {
        isLoopingEnabled = enabled
    }

    fun setMusicFilenameValue(filename: String?) {
        musicFilename = filename
    }

    fun setEntryTrackValue(value: String?) {
        entryTrack = value
    }

    fun setVolumeValue(value: Float) {
        volume = value.coerceIn(0f, 1f)
    }

    fun getMusicDir(context: Context): File {
        val dir = File(context.filesDir, "music")
        // 同名普通文件占位会导致 mkdirs 静默失败，后续写入报 ENOTDIR，需清理后重建
        if (!dir.isDirectory) {
            if (dir.exists()) dir.delete()
            dir.mkdirs()
        }
        return dir
    }

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isMusicEnabled = prefs.getBoolean(KEY_MUSIC_ENABLED, true)
        musicFilename = prefs.getString(KEY_MUSIC_FILENAME, null)
        isAutoPlayEnabled = prefs.getBoolean(KEY_AUTO_PLAY, true)
        isLoopingEnabled = prefs.getBoolean(KEY_LOOPING_ENABLED, false)
        volume = prefs.getFloat(KEY_VOLUME, 1.0f).coerceIn(0f, 1f)
        entryTrack = prefs.getString(KEY_ENTRY_TRACK, null)
        
        // Validate if file exists
        if (isMusicEnabled && musicFilename != null) {
            val file = File(getMusicDir(context), musicFilename!!)
            if (!file.exists()) {
                musicFilename = null
                save(context)
            }
        }
    }

    fun save(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_MUSIC_ENABLED, isMusicEnabled)
            .putString(KEY_MUSIC_FILENAME, musicFilename)
            .putBoolean(KEY_AUTO_PLAY, isAutoPlayEnabled)
            .putBoolean(KEY_LOOPING_ENABLED, isLoopingEnabled)
            .putFloat(KEY_VOLUME, volume)
            .putString(KEY_ENTRY_TRACK, entryTrack)
            .apply()
    }

    suspend fun saveMusicFile(context: Context, uri: Uri): Boolean {
        return try {
            val file = MediaFiles.import(context, uri, getMusicDir(context), "background_music", "mp3")
            val newFilename = file.name
            val oldFilename = musicFilename
            
            // Delete old file if it exists and is different
            if (oldFilename != null && oldFilename != newFilename) {
                val oldFile = File(getMusicDir(context), oldFilename)
                if (oldFile.exists()) {
                    oldFile.delete()
                }
            }
            
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                isMusicEnabled = true
                musicFilename = newFilename
                save(context)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save music file", e)
            false
        }
    }

    fun clearMusic(context: Context) {
        val filename = musicFilename
        if (filename != null) {
            val file = File(getMusicDir(context), filename)
            if (file.exists()) {
                file.delete()
            }
        }
        if (entryTrack == ENTRY_IMPORTED_PREFIX + filename) entryTrack = null
        isMusicEnabled = false
        musicFilename = null
        save(context)
    }

    // ---- Playback progress (resume where the song left off) ----

    /** Stable identity for a track: file path for local files, uri otherwise. */
    fun progressKeyForFile(file: File): String = "file:" + file.absolutePath

    fun progressKeyForUri(uri: Uri): String =
        if (uri.scheme == "file") "file:" + (uri.path ?: uri.toString()) else uri.toString()

    /** Saved position in ms for [key], or 0 to start from the beginning. */
    fun savedPosition(context: Context, key: String): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_PROGRESS_PREFIX + key, 0).coerceAtLeast(0)

    /**
     * Persist [positionMs] for [key]. Positions near the start or the end
     * clear the saved progress instead, so a finished (or barely started)
     * song restarts from the beginning next time.
     */
    fun savePosition(context: Context, key: String, positionMs: Int, durationMs: Int) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (positionMs < 3_000 || (durationMs > 0 && positionMs > durationMs - 3_000)) {
            prefs.edit().remove(KEY_PROGRESS_PREFIX + key).apply()
        } else {
            prefs.edit().putInt(KEY_PROGRESS_PREFIX + key, positionMs).apply()
        }
    }

    fun clearPosition(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_PROGRESS_PREFIX + key).apply()
    }

    /** Last track the entry player was on, so re-entering resumes that song. */
    fun lastTrackKey(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_TRACK, null)

    fun saveLastTrackKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_TRACK, key).apply()
    }

    fun getMusicFile(context: Context): File? {
        return if (musicFilename != null) {
            val file = File(getMusicDir(context), musicFilename!!)
            if (file.isFile) file else null
        } else {
            null
        }
    }
}
