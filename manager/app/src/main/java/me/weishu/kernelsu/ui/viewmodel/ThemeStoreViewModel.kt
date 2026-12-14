package me.weishu.kernelsu.ui.viewmodel

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.data.themestore.LocalTheme
import me.weishu.kernelsu.ksuApp
import org.json.JSONObject

/**
 * Backs the local "my themes" list. The online theme store was removed;
 * local `.fpt` packages under `filesDir/themes/<author>/<name>/` are still
 * listed, applied through the shared importer and deletable here.
 */
class ThemeStoreViewModel : ViewModel() {

    private val context: Context = ksuApp

    var localThemes by mutableStateOf<List<LocalTheme>>(emptyList())
        private set
    var localSearchQuery by mutableStateOf("")
        private set
    var isRefreshingLocal by mutableStateOf(false)
        private set

    val filteredLocalThemes: List<LocalTheme>
        get() = if (localSearchQuery.isBlank()) {
            localThemes
        } else {
            localThemes.filter { it.matches(localSearchQuery) }
        }

    init {
        loadLocalThemes()
    }

    fun onLocalSearchQueryChange(query: String) {
        localSearchQuery = query
    }

    fun deleteTheme(localTheme: LocalTheme) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val file = File(localTheme.localPath)
                val directory = file.parentFile
                file.delete()
                if (directory != null) {
                    directory.listFiles()?.forEach { it.delete() }
                    directory.delete()
                }
            }
            localThemes = localThemes.filterNot { it.id == localTheme.id }
        }
    }

    fun loadLocalThemes() {
        viewModelScope.launch {
            isRefreshingLocal = true
            try {
                localThemes = withContext(Dispatchers.IO) { scanLocalThemes() }
            } finally {
                isRefreshingLocal = false
            }
        }
    }

    private fun scanLocalThemes(): List<LocalTheme> {
        val themesDir = File(context.filesDir, "themes")
        if (!themesDir.exists()) return emptyList()
        val result = mutableListOf<LocalTheme>()
        themesDir.listFiles()?.forEach { authorDir ->
            if (!authorDir.isDirectory) return@forEach
            authorDir.listFiles()?.forEach { themeDir ->
                if (!themeDir.isDirectory) return@forEach
                val themeFile = themeDir.listFiles()
                    ?.firstOrNull { it.isFile && it.name.endsWith(".fpt") }
                    ?: return@forEach
                val previewFile = File(themeDir, PREVIEW_FILE_NAME)
                result += readLocalTheme(
                    themeFile = themeFile,
                    previewFile = previewFile.takeIf { it.exists() },
                    author = authorDir.name,
                )
            }
        }
        return result.distinctBy { it.id }
    }

    private fun readLocalTheme(themeFile: File, previewFile: File?, author: String): LocalTheme {
        val name = themeFile.nameWithoutExtension
        val metaFile = File(themeFile.parentFile, META_FILE_NAME)
        if (metaFile.exists()) {
            runCatching {
                val json = JSONObject(metaFile.readText())
                return LocalTheme(
                    id = json.optString("id", "${author}_$name"),
                    name = json.optString("name", name),
                    author = json.optString("author", author),
                    description = json.optString("description", ""),
                    version = json.optString("version", "unknown"),
                    previewUrl = "",
                    downloadUrl = "",
                    type = json.optString("type", "phone"),
                    source = json.optString("source", "third_party"),
                    localPath = themeFile.absolutePath,
                    previewImagePath = previewFile?.absolutePath ?: "",
                )
            }
        }
        return LocalTheme(
            id = "${author}_$name",
            name = name,
            author = author,
            description = "",
            version = "unknown",
            previewUrl = "",
            downloadUrl = "",
            type = "phone",
            source = "third_party",
            localPath = themeFile.absolutePath,
            previewImagePath = previewFile?.absolutePath ?: "",
        )
    }

    private fun LocalTheme.matches(query: String): Boolean =
        name.contains(query, ignoreCase = true) ||
            author.contains(query, ignoreCase = true) ||
            description.contains(query, ignoreCase = true)

    companion object {
        private const val PREVIEW_FILE_NAME = "Theme.webp"
        private const val META_FILE_NAME = "theme_meta.json"
    }
}
