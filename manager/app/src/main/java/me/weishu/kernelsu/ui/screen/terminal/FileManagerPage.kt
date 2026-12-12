package me.weishu.kernelsu.ui.screen.terminal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.weishu.kernelsu.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class FileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val permissions: String,
)

private enum class ClipboardMode { COPY, MOVE }

private data class Clipboard(val path: String, val mode: ClipboardMode)

private val TEXT_EXTENSIONS = setOf(
    "txt", "sh", "prop", "json", "xml", "md", "log", "conf", "cfg", "ini",
    "yaml", "yml", "toml", "kt", "java", "c", "h", "cpp", "py", "js", "html", "css",
)

private fun formatSize(size: Long): String = when {
    size < 1024 -> "$size B"
    size < 1024 * 1024 -> "%.1f KB".format(Locale.ROOT, size / 1024.0)
    size < 1024 * 1024 * 1024 -> "%.1f MB".format(Locale.ROOT, size / 1024.0 / 1024)
    else -> "%.2f GB".format(Locale.ROOT, size / 1024.0 / 1024 / 1024)
}

private const val MAX_EDIT_BYTES = 1048576L

/** A single path segment: no separators, no traversal, not blank. */
private fun isValidName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

/** StarSU file manager: root browsing via shell, plain fallback without root. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileManagerContent(onRunScript: (String) -> Unit) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val scope = rememberCoroutineScope()
    var currentPath by remember { mutableStateOf("/sdcard") }
    val entries = remember { mutableStateListOf<FileEntry>() }
    var loading by remember { mutableStateOf(true) }
    var isRoot by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var clipboard by remember { mutableStateOf<Clipboard?>(null) }
    var menuEntry by remember { mutableStateOf<FileEntry?>(null) }
    var renameEntry by remember { mutableStateOf<FileEntry?>(null) }
    var deleteEntry by remember { mutableStateOf<FileEntry?>(null) }
    var chmodEntry by remember { mutableStateOf<FileEntry?>(null) }
    var infoEntry by remember { mutableStateOf<FileEntry?>(null) }
    var scriptEntry by remember { mutableStateOf<FileEntry?>(null) }
    var showNewDialog by remember { mutableStateOf(false) }
    var editorPath by remember { mutableStateOf<String?>(null) }
    var editorText by remember { mutableStateOf("") }
    var editorLoading by remember { mutableStateOf(false) }

    fun refresh(clearError: Boolean = true) {
        loading = true
        if (clearError) error = null
        val pathSnapshot = currentPath
        scope.launch(Dispatchers.IO) {
            val root = EasySuShell.isRoot(context)
            val dir = EasySuShell.quote(pathSnapshot)
            val command = "cd -- $dir 2>/dev/null && ls -A1 | while IFS= read -r n; do " +
                "s=\$(stat -c '%F|%s|%Y|%a' -- \"\$n\" 2>/dev/null); " +
                "[ -n \"\$s\" ] && printf '%s|%s\\n' \"\$s\" \"\$n\"; done"
            val (code, output) = EasySuShell.exec(context, command)
            val parsed = output.lines().mapNotNull { line ->
                val parts = line.split("|", limit = 5)
                if (parts.size < 5) return@mapNotNull null
                val name = parts[4]
                if (name.isEmpty()) return@mapNotNull null
                FileEntry(
                    name = name,
                    path = if (pathSnapshot.endsWith("/")) pathSnapshot + name else "$pathSnapshot/$name",
                    isDirectory = parts[0].contains("directory"),
                    size = parts[1].toLongOrNull() ?: 0L,
                    modified = (parts[2].toLongOrNull() ?: 0L) * 1000,
                    permissions = parts[3],
                )
            }.sortedWith(
                compareByDescending<FileEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
            withContext(Dispatchers.Main) {
                isRoot = root
                entries.clear()
                entries.addAll(parsed)
                loading = false
                if (code != 0 && parsed.isEmpty()) {
                    error = output.trim().ifEmpty { "ls failed ($code)" }
                } else if (clearError) {
                    error = null
                }
            }
        }
    }

    fun runOp(command: String) {
        scope.launch(Dispatchers.IO) {
            val (code, output) = EasySuShell.exec(context, command)
            withContext(Dispatchers.Main) {
                // Refresh must not erase the operation error before it is seen.
                refresh(clearError = false)
                error = if (code != 0) {
                    output.trim().ifEmpty { "failed ($code)" }
                } else {
                    null
                }
            }
        }
    }

    fun openEditor(path: String, size: Long = 0L) {
        if (size > MAX_EDIT_BYTES) {
            // Editing would silently truncate the file to the read cap.
            error = "file too large to edit (${formatSize(size)})"
            return
        }
        editorPath = path
        editorLoading = true
        editorText = ""
        scope.launch(Dispatchers.IO) {
            val (_, output) = EasySuShell.exec(
                context,
                "head -c 1048576 -- ${EasySuShell.quote(path)}",
            )
            withContext(Dispatchers.Main) {
                editorText = output
                editorLoading = false
            }
        }
    }

    LaunchedEffect(currentPath) { refresh() }

    BackHandler(enabled = editorPath != null || currentPath != "/") {
        if (editorPath != null) {
            editorPath = null
        } else {
            val parent = File(currentPath).parent
            if (parent != null) currentPath = parent
        }
    }

    // --- dialogs ---
    renameEntry?.let { entry ->
        var name by remember(entry.path) { mutableStateOf(entry.name) }
        AlertDialog(
            onDismissRequest = { renameEntry = null },
            title = { Text(stringResource(R.string.file_rename)) },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        renameEntry = null
                        if (!isValidName(name)) {
                            error = "invalid name: $name"
                        } else if (name != entry.name && entries.any { it.name == name }) {
                            error = "already exists: $name"
                        } else if (name != entry.name) {
                            val dest = File(File(entry.path).parentFile, name).absolutePath
                            runOp(
                                "mv -- ${EasySuShell.quote(entry.path)} " +
                                    EasySuShell.quote(dest),
                            )
                        }
                    },
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { renameEntry = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    deleteEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteEntry = null },
            title = { Text(stringResource(R.string.file_delete)) },
            text = { Text(entry.path, fontFamily = FontFamily.Monospace, fontSize = 13.sp) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteEntry = null
                        runOp("rm -rf -- ${EasySuShell.quote(entry.path)}")
                    },
                ) { Text(stringResource(R.string.file_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteEntry = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    chmodEntry?.let { entry ->
        var mode by remember(entry.path) { mutableStateOf(entry.permissions) }
        AlertDialog(
            onDismissRequest = { chmodEntry = null },
            title = { Text(stringResource(R.string.file_chmod)) },
            text = {
                Column {
                    Text(entry.path, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = mode,
                        onValueChange = { mode = it.filter { c -> c in '0'..'7' }.take(4) },
                        singleLine = true,
                        label = { Text("755 / 644 / 777") },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        chmodEntry = null
                        if (mode.isNotEmpty()) {
                            runOp("chmod $mode -- ${EasySuShell.quote(entry.path)}")
                        }
                    },
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { chmodEntry = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    infoEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { infoEntry = null },
            title = { Text(entry.name) },
            text = {
                Text(
                    buildString {
                        appendLine(entry.path)
                        appendLine(
                            stringResource(
                                R.string.file_info_detail,
                                if (entry.isDirectory) "dir" else formatSize(entry.size),
                                entry.permissions,
                                SimpleDateFormat("yyyy-MM-dd HH:mm", locale)
                                    .format(Date(entry.modified)),
                            ),
                        )
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = { infoEntry = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }
    scriptEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { scriptEntry = null },
            title = { Text(entry.name) },
            text = { Text(entry.path, fontFamily = FontFamily.Monospace, fontSize = 13.sp) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scriptEntry = null
                        onRunScript(entry.path)
                    },
                ) { Text(stringResource(R.string.run_script)) }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            scriptEntry = null
                            openEditor(entry.path, entry.size)
                        },
                    ) { Text(stringResource(R.string.file_edit)) }
                    TextButton(onClick = { scriptEntry = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            },
        )
    }
    if (showNewDialog) {
        var name by remember { mutableStateOf("") }
        var isFolder by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showNewDialog = false },
            title = { Text(stringResource(R.string.file_new)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.file_name)) },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { isFolder = false }) {
                            Text(
                                stringResource(R.string.file_new_file),
                                fontWeight = if (!isFolder) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                        TextButton(onClick = { isFolder = true }) {
                            Text(
                                stringResource(R.string.file_new_folder),
                                fontWeight = if (isFolder) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNewDialog = false
                        if (!isValidName(name)) {
                            error = "invalid name: $name"
                        } else if (entries.any { it.name == name }) {
                            error = "already exists: $name"
                        } else {
                            val dest = if (currentPath.endsWith("/")) {
                                currentPath + name
                            } else {
                                "$currentPath/$name"
                            }
                            runOp(
                                if (isFolder) {
                                    "mkdir -- ${EasySuShell.quote(dest)}"
                                } else {
                                    "touch -- ${EasySuShell.quote(dest)}"
                                },
                            )
                        }
                    },
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showNewDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    // --- editor ---
    val editing = editorPath
    if (editing != null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            File(editing).name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Bold,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { editorPath = null }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        }
                    },
                    actions = {
                        TextButton(
                            enabled = !editorLoading,
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val tmp = File(context.cacheDir, "easysu_edit.tmp")
                                    tmp.writeText(editorText)
                                    val (code, output) = EasySuShell.exec(
                                        context,
                                        "cp -- ${EasySuShell.quote(tmp.absolutePath)} " +
                                            EasySuShell.quote(editing),
                                    )
                                    withContext(Dispatchers.Main) {
                                        if (code == 0) {
                                            editorPath = null
                                            refresh()
                                        } else {
                                            error = output.trim()
                                        }
                                    }
                                }
                            },
                        ) { Text(stringResource(R.string.file_save)) }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding).padding(12.dp),
            ) {
                if (editorLoading) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                } else {
                    OutlinedTextField(
                        value = editorText,
                        onValueChange = { editorText = it },
                        modifier = Modifier.fillMaxSize(),
                        shape = RoundedCornerShape(20.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                    )
                }
            }
        }
        return
    }

    // --- browser ---
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            stringResource(R.string.file_manager),
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            currentPath,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    if (currentPath != "/") {
                        IconButton(
                            onClick = {
                                File(currentPath).parent?.let { currentPath = it }
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        }
                    }
                },
                actions = {
                    if (clipboard != null) {
                        IconButton(
                            onClick = {
                                val clip = clipboard ?: return@IconButton
                                clipboard = null
                                val destName = File(clip.path).name
                                val dest = if (currentPath.endsWith("/")) {
                                    currentPath + destName
                                } else {
                                    "$currentPath/$destName"
                                }
                                when {
                                    dest == clip.path ->
                                        error = "already exists: $destName"
                                    dest.startsWith(clip.path.trimEnd('/') + "/") ->
                                        error = "cannot copy a folder into itself"
                                    entries.any { it.name == destName } ->
                                        error = "already exists: $destName"
                                    else -> runOp(
                                    when (clip.mode) {
                                        ClipboardMode.COPY ->
                                            "cp -r -- ${EasySuShell.quote(clip.path)} " +
                                                EasySuShell.quote(dest)
                                        ClipboardMode.MOVE ->
                                            "mv -- ${EasySuShell.quote(clip.path)} " +
                                                EasySuShell.quote(dest)
                                        },
                                    )
                                }
                            },
                        ) {
                            Icon(
                                Icons.Filled.Save,
                                contentDescription = stringResource(R.string.file_paste),
                            )
                        }
                    }
                    IconButton(onClick = { showNewDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.file_new))
                    }
                    IconButton(onClick = { refresh() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 12.dp),
        ) {
            if (isRoot == false) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                ) {
                    Text(
                        stringResource(R.string.file_no_root),
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            if (loading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(entries, key = { it.path }) { entry ->
                        Card(
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            modifier = Modifier.fillMaxWidth().clickable {
                                when {
                                    entry.isDirectory -> currentPath = entry.path
                                    entry.name.endsWith(".sh", ignoreCase = true) ->
                                        scriptEntry = entry
                                    entry.name.substringAfterLast('.', "")
                                        .lowercase(Locale.ROOT) in TEXT_EXTENSIONS ->
                                        openEditor(entry.path, entry.size)
                                    else -> infoEntry = entry
                                }
                            },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                            ) {
                                Icon(
                                    imageVector = when {
                                        entry.isDirectory -> Icons.Filled.Folder
                                        entry.name.endsWith(".sh", ignoreCase = true) ->
                                            Icons.Filled.PlayArrow
                                        else -> Icons.Filled.Description
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp),
                                )
                                Spacer(Modifier.size(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        entry.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        buildString {
                                            if (!entry.isDirectory) {
                                                append(formatSize(entry.size))
                                                append("  ")
                                            }
                                            append(entry.permissions)
                                            append("  ")
                                            append(
                                                SimpleDateFormat(
                                                    "yyyy-MM-dd HH:mm",
                                                    locale,
                                                ).format(Date(entry.modified)),
                                            )
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Box {
                                    IconButton(onClick = { menuEntry = entry }) {
                                        Icon(Icons.Filled.MoreVert, contentDescription = null)
                                    }
                                    DropdownMenu(
                                        expanded = menuEntry == entry,
                                        onDismissRequest = { menuEntry = null },
                                    ) {
                                        if (entry.name.endsWith(".sh", ignoreCase = true)) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.run_script)) },
                                                leadingIcon = {
                                                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                                },
                                                onClick = {
                                                    menuEntry = null
                                                    onRunScript(entry.path)
                                                },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.file_copy)) },
                                            leadingIcon = {
                                                Icon(Icons.Filled.ContentCopy, contentDescription = null)
                                            },
                                            onClick = {
                                                menuEntry = null
                                                clipboard = Clipboard(entry.path, ClipboardMode.COPY)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.file_move)) },
                                            leadingIcon = {
                                                Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = null)
                                            },
                                            onClick = {
                                                menuEntry = null
                                                clipboard = Clipboard(entry.path, ClipboardMode.MOVE)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.file_rename)) },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Filled.Edit,
                                                    contentDescription = null,
                                                )
                                            },
                                            onClick = {
                                                menuEntry = null
                                                renameEntry = entry
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.file_chmod)) },
                                            leadingIcon = {
                                                Icon(Icons.Filled.Lock, contentDescription = null)
                                            },
                                            onClick = {
                                                menuEntry = null
                                                chmodEntry = entry
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.file_info)) },
                                            leadingIcon = {
                                                Icon(Icons.Filled.Info, contentDescription = null)
                                            },
                                            onClick = {
                                                menuEntry = null
                                                infoEntry = entry
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.file_delete)) },
                                            leadingIcon = {
                                                Icon(Icons.Filled.Delete, contentDescription = null)
                                            },
                                            onClick = {
                                                menuEntry = null
                                                deleteEntry = entry
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
