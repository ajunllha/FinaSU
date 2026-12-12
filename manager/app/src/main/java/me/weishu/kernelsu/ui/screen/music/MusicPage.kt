package me.weishu.kernelsu.ui.screen.music

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.R
import me.weishu.kernelsu.media.MusicConfig
import me.weishu.kernelsu.ui.component.EasySuGlass
import me.weishu.kernelsu.ui.component.easySuGradientBorder

data class MusicTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val uri: Uri,
    val imported: Boolean = false,
    val builtin: Boolean = false,
)

private fun musicPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

/** StarSU local music page: MediaStore scan, list, play/pause, seek, prev/next. */
@Composable
fun MusicPage(bottomPadding: Dp) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, musicPermission()) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    var tracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val importDoneText = stringResource(R.string.music_import_done)
    val importFailedText = stringResource(R.string.music_import_failed)
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val count = withContext(Dispatchers.IO) { importTracks(context, uris) }
            if (count > 0) {
                refreshKey++
                Toast.makeText(
                    context, importDoneText.format(count), Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(context, importFailedText, Toast.LENGTH_SHORT).show()
            }
        }
    }
    LaunchedEffect(hasPermission, refreshKey) {
        tracks = withContext(Dispatchers.IO) {
            queryBuiltinTracks(context) + queryImportedTracks(context) +
                if (hasPermission) queryTracks(context) else emptyList()
        }
        loaded = true
    }

    val player = remember { MediaPlayer() }
    // Identity by uri, not index: importing/granting refreshes the list and
    // shifts indices, which would point the controls at the wrong track.
    var currentUri by remember { mutableStateOf<String?>(null) }
    val currentIndex = tracks.indexOfFirst { it.uri.toString() == currentUri }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    fun saveCurrentProgress() {
        val uri = currentUri ?: return
        if (durationMs <= 0L) return
        val pos = runCatching { player.currentPosition }.getOrDefault(positionMs.toInt())
        MusicConfig.savePosition(
            context, MusicConfig.progressKeyForUri(Uri.parse(uri)), pos, durationMs.toInt()
        )
    }

    /** Manual select/switch resumes that song's saved progress. */
    fun playAt(index: Int) {
        if (index !in tracks.indices) return
        // Manual playback takes over from the auto-playing embedded tracks.
        me.weishu.kernelsu.media.MusicManager.pause()
        val track = tracks[index]
        val sameTrack = currentUri == track.uri.toString()
        if (currentUri != null && !sameTrack) saveCurrentProgress()
        runCatching {
            player.reset()
            player.setDataSource(context, track.uri)
            player.prepare()
            val duration = player.duration.coerceAtLeast(0)
            // Tapping the current song again restarts it; switching songs
            // resumes the other song's saved progress.
            val resumeAt = if (sameTrack) {
                MusicConfig.clearPosition(context, MusicConfig.progressKeyForUri(track.uri))
                0
            } else {
                MusicConfig.savedPosition(context, MusicConfig.progressKeyForUri(track.uri))
            }
            val startAt = if (resumeAt in 1 until (duration - 3_000).coerceAtLeast(1)) {
                player.seekTo(resumeAt)
                resumeAt
            } else {
                0
            }
            player.start()
            currentUri = track.uri.toString()
            if (track.builtin) {
                MusicConfig.saveLastTrackKey(
                    context, MusicConfig.progressKeyForUri(track.uri)
                )
            }
            isPlaying = true
            positionMs = startAt.toLong()
            durationMs = duration.toLong()
        }.onFailure {
            runCatching { player.reset() }
            isPlaying = false
        }
    }

    val latestTracks by rememberUpdatedState(tracks)
    val latestIndex by rememberUpdatedState(currentIndex)
    val latestUri by rememberUpdatedState(currentUri)
    val latestDuration by rememberUpdatedState(durationMs)
    DisposableEffect(Unit) {
        player.setOnCompletionListener {
            val list = latestTracks
            // Finished song restarts from the beginning next time.
            list.getOrNull(latestIndex)?.let {
                MusicConfig.clearPosition(context, MusicConfig.progressKeyForUri(it.uri))
            }
            if (list.isNotEmpty()) {
                val next = (latestIndex + 1).mod(list.size)
                val track = list[next]
                // Auto-advance always starts the next song from the beginning.
                MusicConfig.clearPosition(context, MusicConfig.progressKeyForUri(track.uri))
                runCatching {
                    player.reset()
                    player.setDataSource(context, track.uri)
                    player.prepare()
                    player.start()
                    currentUri = track.uri.toString()
                    isPlaying = true
                    positionMs = 0L
                    durationMs = player.duration.toLong().coerceAtLeast(0L)
                }.onFailure { isPlaying = false }
            } else {
                isPlaying = false
            }
        }
        player.setOnErrorListener { _, _, _ ->
            isPlaying = false
            true
        }
        onDispose {
            // Leaving the page: keep progress so re-selecting resumes here.
            val uri = latestUri
            if (uri != null && latestDuration > 0L) {
                val pos = runCatching { player.currentPosition }.getOrDefault(0)
                MusicConfig.savePosition(
                    context, MusicConfig.progressKeyForUri(Uri.parse(uri)),
                    pos, latestDuration.toInt()
                )
            }
            runCatching { player.release() }
        }
    }

    LaunchedEffect(isPlaying, currentIndex) {
        var ticks = 0
        while (isPlaying) {
            positionMs = runCatching { player.currentPosition.toLong() }.getOrDefault(positionMs)
            if (++ticks % 10 == 0) saveCurrentProgress()
            delay(500)
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(bottom = bottomPadding),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.music),
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { importLauncher.launch(arrayOf("audio/*")) }) {
                Text(stringResource(R.string.music_import))
            }
        }
        if (!hasPermission) {
            // Builtin/imported tracks keep the list non-empty, so the grant
            // entry must not depend on the list being empty.
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.music_no_permission),
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { permissionLauncher.launch(musicPermission()) }) {
                    Text(stringResource(R.string.music_grant))
                }
            }
        }
        when {
            loaded && tracks.isEmpty() -> {
                Text(
                    stringResource(R.string.music_empty),
                    color = Color.White,
                    modifier = Modifier.padding(20.dp),
                )
            }
            else -> {
                LazyColumn(modifier = Modifier.weight(1f).padding(horizontal = 16.dp)) {
                    itemsIndexed(tracks, key = { _, track -> track.uri.toString() }) { index, track ->
                        val selected = index == currentIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(
                                    if (selected) EasySuGlass.Violet.copy(alpha = 0.35f)
                                    else Color.White.copy(alpha = 0.08f)
                                )
                                .clickable { playAt(index) }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (selected && isPlaying) Icons.Filled.Pause else Icons.Filled.MusicNote,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(
                                    track.title,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                )
                                Text(
                                    if (track.builtin) {
                                        stringResource(R.string.music_builtin)
                                    } else if (track.imported) {
                                        stringResource(R.string.music_imported)
                                    } else {
                                        track.artist.ifBlank {
                                            stringResource(R.string.music_unknown_artist)
                                        }
                                    },
                                    color = EasySuGlass.Muted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                formatDuration(track.durationMs),
                                color = EasySuGlass.Muted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }

        if (currentIndex in tracks.indices) {
            val track = tracks[currentIndex]
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF0A1E52).copy(alpha = 0.72f))
                    .easySuGradientBorder(RoundedCornerShape(24.dp))
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Text(
                    track.title,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    track.artist.ifBlank { stringResource(R.string.music_unknown_artist) },
                    color = EasySuGlass.Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Slider(
                    value = if (durationMs > 0) {
                        (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
                    } else {
                        0f
                    },
                    onValueChange = { fraction ->
                        if (durationMs > 0) {
                            val target = (fraction * durationMs).toLong()
                            runCatching { player.seekTo(target.toInt()) }
                            positionMs = target
                        }
                    },
                    onValueChangeFinished = { saveCurrentProgress() },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(formatDuration(positionMs), color = EasySuGlass.Muted, fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = {
                        playAt((currentIndex - 1 + tracks.size) % tracks.size)
                    }) {
                        Icon(Icons.Filled.SkipPrevious, null, tint = Color.White)
                    }
                    IconButton(
                        onClick = {
                            runCatching {
                                if (isPlaying) {
                                    player.pause()
                                    saveCurrentProgress()
                                } else {
                                    player.start()
                                }
                                isPlaying = !isPlaying
                            }
                        },
                        modifier = Modifier.size(56.dp),
                    ) {
                        Icon(
                            if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                    IconButton(onClick = { playAt((currentIndex + 1) % tracks.size) }) {
                        Icon(Icons.Filled.SkipNext, null, tint = Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(formatDuration(durationMs), color = EasySuGlass.Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

private fun queryTracks(context: android.content.Context): List<MusicTrack> {
    val projection = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.DURATION,
    )
    val result = mutableListOf<MusicTrack>()
    runCatching {
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0",
            null,
            "${MediaStore.Audio.Media.TITLE} ASC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                result += MusicTrack(
                    id = id,
                    title = cursor.getString(titleCol) ?: "",
                    artist = cursor.getString(artistCol) ?: "",
                    durationMs = cursor.getLong(durationCol),
                    uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
                    ),
                )
            }
        }
    }
    return result
}

private fun importedMusicDir(context: android.content.Context): File =
    File(context.filesDir, "music").apply { mkdirs() }

/** Copy user-picked audio into the app dir so it stays playable without permission. */
private fun importTracks(context: android.content.Context, uris: List<Uri>): Int {
    var count = 0
    val dir = importedMusicDir(context)
    for (uri in uris) {
        var destFile: File? = null
        runCatching {
            var name = "music_${System.currentTimeMillis()}"
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
            name = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
            var dest = File(dir, name)
            if (dest.exists()) {
                val base = name.substringBeforeLast('.', name)
                val ext = name.substringAfterLast('.', "")
                dest = File(
                    dir,
                    base + "_" + System.currentTimeMillis() +
                        if (ext.isEmpty()) "" else ".$ext"
                )
            }
            destFile = dest
            val input = context.contentResolver.openInputStream(uri)
                ?: error("cannot open picked audio")
            input.use { stream ->
                dest.outputStream().use { stream.copyTo(it) }
            }
            if (dest.length() == 0L) {
                error("empty audio file")
            }
            count++
        }.onFailure {
            // Do not leave a partial file behind to be listed as a track.
            destFile?.let { runCatching { it.delete() } }
        }
    }
    return count
}

private fun queryImportedTracks(context: android.content.Context): List<MusicTrack> {
    val dir = importedMusicDir(context)
    val files = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
    return files.sortedBy { it.name.lowercase(Locale.ROOT) }.map { file ->
        var duration = 0L
        runCatching {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                duration = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
            } finally {
                retriever.release()
            }
        }
        MusicTrack(
            id = -file.absolutePath.hashCode().toLong(),
            title = file.nameWithoutExtension,
            artist = "",
            durationMs = duration,
            uri = Uri.fromFile(file),
            imported = true,
        )
    }
}


/** Tracks embedded in assets/music, copied to filesDir on first use so MediaPlayer can play them. */
private fun queryBuiltinTracks(context: android.content.Context): List<MusicTrack> {
    val names = runCatching {
        context.assets.list("music")?.filter { it.endsWith(".mp3", ignoreCase = true) } ?: emptyList()
    }.getOrDefault(emptyList())
    if (names.isEmpty()) return emptyList()
    val dir = File(context.filesDir, "builtin_music").apply { mkdirs() }
    val meta = mapOf(
        "yanse" to ("\u989c\u8272" to "Gareth.T"),
        "mingyun" to ("\u547d\u8fd0" to "\u5bb6\u5bb6"),
        "lost" to ("Lost" to ""),
    )
    return names.sorted().mapNotNull { name ->
        runCatching {
            val dest = File(dir, name)
            if (!dest.exists() || dest.length() == 0L) {
                // Copy via a temp file so an interrupted first copy cannot
                // leave a truncated track that is never re-copied.
                val tmp = File(dir, "$name.tmp")
                context.assets.open("music/$name").use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                if (tmp.length() == 0L || !tmp.renameTo(dest)) {
                    tmp.delete()
                    error("builtin copy failed")
                }
            }
            var duration = 0L
            runCatching {
                val retriever = android.media.MediaMetadataRetriever()
                try {
                    retriever.setDataSource(dest.absolutePath)
                    duration = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                } finally {
                    retriever.release()
                }
            }
            val key = name.substringBeforeLast('.').lowercase(Locale.ROOT)
            val (title, artist) = meta[key] ?: (name.substringBeforeLast('.') to "")
            MusicTrack(
                id = -("builtin:$name").hashCode().toLong(),
                title = title,
                artist = artist,
                durationMs = duration,
                uri = Uri.fromFile(dest),
                builtin = true,
            )
        }.getOrNull()
    }
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(Locale.ROOT, totalSeconds / 60, totalSeconds % 60)
}
