package me.weishu.kernelsu.media

import android.app.Application
import android.content.Context
import android.media.MediaPlayer
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** Main-process, foreground-only player. All player operations run on the main thread. */
object MusicManager : DefaultLifecycleObserver {
    private var initialized = false
    private var player: MediaPlayer? = null
    private var prepared = false
    private var requested = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progressJob: Job? = null
    private var builtinIndex = 0
    private var currentKey: String? = null
    private var startFromBeginning = false
    private val playingState = MutableStateFlow(false)
    private val positionState = MutableStateFlow(0)
    private val durationState = MutableStateFlow(0)
    private val errorState = MutableStateFlow(false)
    val isPlaying = playingState.asStateFlow()
    val currentPosition = positionState.asStateFlow()
    val duration = durationState.asStateFlow()
    val hasError = errorState.asStateFlow()

    private val foreground: Boolean
        get() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun init(context: Context) {
        if (initialized || Application.getProcessName() != context.packageName) return
        initialized = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    fun play() {
        if (!MusicConfig.isMusicEnabled) return
        requested = true
        errorState.value = false
        if (player == null) prepare() else if (prepared && foreground) start()
    }

    /** Embedded tracks (assets/music), 颜色 first then 命运, copied out for MediaPlayer. */
    private fun builtinFiles(): List<File> {
        val context = me.weishu.kernelsu.ksuApp
        val names = runCatching {
            context.assets.list("music")?.filter { it.endsWith(".mp3", ignoreCase = true) }
        }.getOrNull().orEmpty()
        val order = listOf("yanse.mp3", "mingyun.mp3", "lost.mp3")
        val dir = File(context.filesDir, "builtin_music").apply { mkdirs() }
        return names.sortedBy { order.indexOf(it.lowercase()).let { i -> if (i < 0) order.size else i } }
            .mapNotNull { name ->
                runCatching {
                    val dest = File(dir, name)
                    if (!dest.exists() || dest.length() == 0L) {
                        val tmp = File(dir, "$name.tmp")
                        context.assets.open("music/$name").use { input ->
                            tmp.outputStream().use { input.copyTo(it) }
                        }
                        if (tmp.length() == 0L || !tmp.renameTo(dest)) {
                            tmp.delete()
                            error("builtin copy failed")
                        }
                    }
                    dest
                }.getOrNull()
            }
    }

    /** The single entry track chosen in Settings, or null for the default. */
    private fun selectedEntryFile(): File? {
        val context = me.weishu.kernelsu.ksuApp
        val selection = MusicConfig.entryTrack ?: return null
        return when {
            selection.startsWith(MusicConfig.ENTRY_BUILTIN_PREFIX) -> {
                val name = selection.removePrefix(MusicConfig.ENTRY_BUILTIN_PREFIX)
                builtinFiles().firstOrNull { it.name.equals(name, ignoreCase = true) }
            }
            selection.startsWith(MusicConfig.ENTRY_IMPORTED_PREFIX) -> {
                val name = selection.removePrefix(MusicConfig.ENTRY_IMPORTED_PREFIX)
                // Basename only: the stored value must stay inside the music dir.
                File(MusicConfig.getMusicDir(context), File(name).name)
                    .takeIf { it.isFile }
            }
            else -> null
        }
    }

    private fun prepare() {
        if (!initialized) return
        val context = me.weishu.kernelsu.ksuApp
        val selected = selectedEntryFile()
        val custom = if (selected == null) {
            MusicConfig.getMusicFile(context)
        } else {
            null
        }
        val builtin = if (selected == null && custom == null) builtinFiles() else emptyList()
        if (builtin.isNotEmpty() && !startFromBeginning) {
            // Resume the song that was playing last time, not always the first.
            val last = MusicConfig.lastTrackKey(context)
            val idx = builtin.indexOfFirst { MusicConfig.progressKeyForFile(it) == last }
            if (idx >= 0) builtinIndex = idx
        }
        val file = selected ?: custom
            ?: builtin.getOrNull(builtinIndex % builtin.size.coerceAtLeast(1)) ?: return
        val key = MusicConfig.progressKeyForFile(file)
        currentKey = key
        MusicConfig.saveLastTrackKey(context, key)
        val resumeAt = if (startFromBeginning) {
            MusicConfig.clearPosition(context, key)
            0
        } else {
            MusicConfig.savedPosition(context, key)
        }
        startFromBeginning = false
        val current = MediaPlayer()
        player = current
        runCatching {
            current.setDataSource(file.path)
            current.setVolume(MusicConfig.volume, MusicConfig.volume)
            // A single chosen entry song loops; the default playlist advances.
            current.isLooping = selected != null ||
                (custom != null && MusicConfig.isLoopingEnabled)
            current.setOnPreparedListener {
                if (player === it) {
                    prepared = true
                    durationState.value = it.duration
                    if (resumeAt > 0 && resumeAt < it.duration - 3_000) {
                        runCatching { it.seekTo(resumeAt) }
                        positionState.value = resumeAt
                    }
                    if (requested && foreground && MusicConfig.isMusicEnabled) start()
                }
            }
            current.setOnCompletionListener {
                if (!it.isLooping) {
                    progressJob?.cancel()
                    playingState.value = false
                    positionState.value = 0
                    // Finished: next time this song starts from the beginning.
                    MusicConfig.clearPosition(me.weishu.kernelsu.ksuApp, key)
                    if (selected == null && custom == null && requested && foreground && MusicConfig.isMusicEnabled) {
                        // Advance the embedded playlist (颜色 -> 命运 -> ...),
                        // the next song always starts from the beginning.
                        builtinIndex++
                        startFromBeginning = true
                        val old = player
                        player = null
                        prepared = false
                        runCatching { old?.release() }
                        prepare()
                    } else {
                        requested = false
                    }
                }
            }
            current.setOnErrorListener { _, _, _ -> fail(); true }
            current.prepareAsync()
        }.onFailure { fail(it) }
    }

    private fun start() {
        runCatching {
            player?.start()
            playingState.value = true
            progressJob?.cancel()
            progressJob = scope.launch {
                var ticks = 0
                while (isActive) {
                    val pos = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
                    positionState.value = pos
                    // Persist progress every ~5s so killing the app still resumes.
                    if (++ticks % 10 == 0) saveProgress(pos)
                    delay(500)
                }
            }
        }.onFailure { fail(it) }
    }

    fun pause() {
        requested = false
        suspendPlayback()
    }

    private fun saveProgress(positionMs: Int? = null) {
        val key = currentKey ?: return
        if (!prepared) return
        val pos = positionMs ?: runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
        MusicConfig.savePosition(me.weishu.kernelsu.ksuApp, key, pos, durationState.value)
    }

    private fun suspendPlayback() {
        progressJob?.cancel()
        // Save before pausing: backgrounding/exiting stops playback, and the
        // next entry resumes from here.
        saveProgress()
        if (prepared) runCatching { if (player?.isPlaying == true) player?.pause() }
        playingState.value = false
    }

    fun toggle() { if (requested) pause() else play() }

    fun seekTo(position: Int) {
        if (!prepared) return
        val target = position.coerceIn(0, durationState.value)
        runCatching { player?.seekTo(target); positionState.value = target }
        saveProgress(target)
    }

    fun stop() {
        progressJob?.cancel()
        saveProgress()
        val old = player
        player = null
        prepared = false
        requested = false
        runCatching { old?.release() }
        playingState.value = false
        positionState.value = 0
        durationState.value = 0
    }

    fun updateVolume(volume: Float) { runCatching { player?.setVolume(volume, volume) } }
    fun updateLooping(looping: Boolean) { runCatching { player?.isLooping = looping } }

    fun reload() {
        val resume = requested || MusicConfig.isAutoPlayEnabled
        stop()
        if (MusicConfig.isMusicEnabled && resume && foreground) play()
    }

    private fun fail(error: Throwable? = null) {
        Log.w("MusicManager", "Unable to play background music", error)
        stop()
        errorState.value = true
    }

    override fun onStart(owner: LifecycleOwner) {
        if (MusicConfig.isMusicEnabled && (requested || MusicConfig.isAutoPlayEnabled)) play()
    }

    override fun onStop(owner: LifecycleOwner) { suspendPlayback() }
}
