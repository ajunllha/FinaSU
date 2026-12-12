package me.weishu.kernelsu.ui.screen.terminal

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.component.easySuGradientBorder
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_LINES = 2000
private const val MAX_LINE_LENGTH = 4000
private const val PREFS = "starsu_terminal"
private const val KEY_SAVED_PATHS = "saved_script_paths"
private const val KEY_SELECTED = "selected_script"

/** A script the user saved for one-tap execution. */
private data class SavedScript(
    val name: String,
    val path: String,
    /** True when copied into the app's own scripts dir by the picker. */
    val imported: Boolean,
)

private class ScriptRun {
    var process: Process? = null

    @Volatile
    var generation: Int = 0

    fun destroy() {
        generation++
        runCatching { process?.destroyForcibly() }
        process = null
    }
}

private fun scriptsDir(context: Context): File =
    File(context.filesDir, "scripts").apply { mkdirs() }

private fun loadScripts(context: Context): List<SavedScript> {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val imported = scriptsDir(context).listFiles()
        ?.filter { it.isFile }
        ?.sortedBy { it.name.lowercase() }
        ?.map { SavedScript(it.name, it.absolutePath, imported = true) }
        .orEmpty()
    val external = prefs.getStringSet(KEY_SAVED_PATHS, emptySet()).orEmpty()
        .sorted()
        .map { SavedScript(File(it).name.ifBlank { it }, it, imported = false) }
    return imported + external
}

/** StarSU terminal page: saved scripts, one-tap run, log sheet on execute. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalPage(bottomPadding: Dp) {
    var tab by remember { mutableIntStateOf(0) }
    var pendingScript by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(bottom = bottomPadding),
    ) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            SegmentedButton(
                selected = tab == 0,
                onClick = { tab = 0 },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            ) { Text(stringResource(R.string.terminal)) }
            SegmentedButton(
                selected = tab == 1,
                onClick = { tab = 1 },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            ) { Text(stringResource(R.string.file_manager)) }
        }
        Box(modifier = Modifier.weight(1f)) {
            if (tab == 0) {
                TerminalContent(
                    pendingScript = pendingScript,
                    onScriptConsumed = { pendingScript = null },
                )
            } else {
                FileManagerContent(
                    onRunScript = { path ->
                        pendingScript = path
                        tab = 0
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TerminalContent(
    pendingScript: String?,
    onScriptConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    val run = remember { ScriptRun() }
    val logLines = remember { mutableStateListOf<String>() }
    val logListState = rememberLazyListState()

    var scripts by remember { mutableStateOf(loadScripts(context)) }
    var selectedPath by remember {
        mutableStateOf(prefs.getString(KEY_SELECTED, null))
    }
    var isRoot by remember { mutableStateOf<Boolean?>(null) }
    var logScript by remember { mutableStateOf<SavedScript?>(null) }
    var logRunning by remember { mutableStateOf(false) }
    var logExitCode by remember { mutableStateOf<Int?>(null) }
    var logStopped by remember { mutableStateOf(false) }
    var inputText by remember { mutableStateOf("") }

    val selected = scripts.firstOrNull { it.path == selectedPath } ?: scripts.firstOrNull()

    fun refreshScripts() {
        scripts = loadScripts(context)
    }

    fun select(script: SavedScript) {
        selectedPath = script.path
        prefs.edit().putString(KEY_SELECTED, script.path).apply()
    }

    fun appendLog(text: String) {
        logLines.add(text.take(MAX_LINE_LENGTH))
        while (logLines.size > MAX_LINES) logLines.removeAt(0)
    }

    fun startRun(script: SavedScript) {
        run.destroy()
        val gen = run.generation
        logLines.clear()
        inputText = ""
        logExitCode = null
        logStopped = false
        logRunning = true
        appendLog("$ sh ${script.path}")
        scope.launch(Dispatchers.IO) {
            val root = EasySuShell.isRoot(context)
            withContext(Dispatchers.Main) { isRoot = root }
            val process = runCatching {
                EasySuShell.startCommand(context, "sh ${EasySuShell.quote(script.path)}")
            }.getOrElse { e ->
                withContext(Dispatchers.Main) {
                    if (run.generation == gen) {
                        appendLog("shell failed: ${e.message}")
                        logRunning = false
                    }
                }
                return@launch
            }
            if (run.generation != gen) {
                runCatching { process.destroyForcibly() }
                return@launch
            }
            run.process = process
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (run.generation == gen) {
                        scope.launch(Dispatchers.Main) { appendLog(line) }
                    }
                }
            }
            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            withContext(Dispatchers.Main) {
                if (run.generation == gen) {
                    logExitCode = code
                    logRunning = false
                    run.process = null
                }
            }
        }
    }

    fun runScript(script: SavedScript) {
        select(script)
        logScript = script
        startRun(script)
    }

    fun sendInput() {
        val text = inputText
        if (text.isEmpty() || !logRunning) return
        inputText = ""
        appendLog("> $text")
        val process = run.process ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                process.outputStream.write((text + "\n").toByteArray())
                process.outputStream.flush()
            }
        }
    }

    fun stopRun() {
        if (!logRunning) return
        run.destroy()
        logRunning = false
        logStopped = true
        appendLog("^C")
    }

    fun closeLog() {
        stopRun()
        logScript = null
    }

    fun deleteScript(script: SavedScript) {
        scope.launch(Dispatchers.IO) {
            if (script.imported) {
                runCatching { File(script.path).delete() }
            } else {
                val saved = prefs.getStringSet(KEY_SAVED_PATHS, emptySet()).orEmpty()
                prefs.edit().putStringSet(KEY_SAVED_PATHS, saved - script.path).apply()
            }
            withContext(Dispatchers.Main) {
                if (selectedPath == script.path) {
                    selectedPath = null
                    prefs.edit().remove(KEY_SELECTED).apply()
                }
                refreshScripts()
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshScripts()
        withContext(Dispatchers.IO) { isRoot = EasySuShell.isRoot(context) }
    }
    DisposableEffect(Unit) { onDispose { run.destroy() } }

    LaunchedEffect(pendingScript) {
        val path = pendingScript ?: return@LaunchedEffect
        onScriptConsumed()
        // Tapped in the file manager: save it to the list and run it now.
        val saved = prefs.getStringSet(KEY_SAVED_PATHS, emptySet()).orEmpty()
        if (path !in saved && scripts.none { it.path == path }) {
            prefs.edit().putStringSet(KEY_SAVED_PATHS, saved + path).apply()
            refreshScripts()
        }
        val script = scripts.firstOrNull { it.path == path }
            ?: SavedScript(File(path).name.ifBlank { path }, path, imported = false)
        runScript(script)
    }

    LaunchedEffect(logLines.size) {
        if (logLines.isNotEmpty()) logListState.animateScrollToItem(logLines.lastIndex)
    }

    val scriptPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val name = runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
                }
            }.getOrNull() ?: "script.sh"
            // DISPLAY_NAME is attacker-controlled: basename + sanitize so it
            // cannot escape the scripts dir.
            val safeName = File(name).name
                .replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
                .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "script.sh"
            val dir = scriptsDir(context)
            var dest = File(dir, safeName)
            var suffix = 2
            while (dest.exists()) {
                val base = safeName.substringBeforeLast('.', safeName)
                val ext = safeName.substringAfterLast('.', "")
                dest = File(dir, if (ext.isEmpty()) "${base}_$suffix" else "${base}_$suffix.$ext")
                suffix++
            }
            val copied = runCatching {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("cannot open picked script")
                input.use { inputStream ->
                    dest.outputStream().use { inputStream.copyTo(it) }
                }
                dest.length() > 0
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (!copied) {
                    runCatching { dest.delete() }
                    Toast.makeText(
                        context,
                        resources.getString(R.string.script_add_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@withContext
                }
                refreshScripts()
                select(SavedScript(dest.name, dest.absolutePath, imported = true))
                Toast.makeText(
                    context,
                    resources.getString(R.string.script_added, dest.name),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // Log sheet: only opened by executing a script.
    logScript?.let { script ->
        ModalBottomSheet(
            onDismissRequest = { closeLog() },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
            containerColor = Color(0xFF171126),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            script.name,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                logRunning -> stringResource(R.string.script_running)
                                logStopped -> stringResource(R.string.script_stopped)
                                logExitCode != null ->
                                    stringResource(R.string.script_done, logExitCode ?: 0)
                                else -> ""
                            },
                            fontSize = 13.sp,
                            color = Color(0xFFB9C8F2),
                        )
                    }
                    if (logRunning) {
                        TextButton(onClick = { stopRun() }) {
                            Icon(Icons.Filled.Stop, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.script_stop))
                        }
                    } else {
                        TextButton(onClick = { startRun(script) }) {
                            Icon(Icons.Filled.Refresh, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.script_rerun))
                        }
                    }
                    TextButton(onClick = { closeLog() }) {
                        Text(stringResource(R.string.close))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 420.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF211640), Color(0xFF120B24)),
                            ),
                        )
                        .easySuGradientBorder(RoundedCornerShape(20.dp)),
                ) {
                    SelectionContainer {
                        LazyColumn(
                            state = logListState,
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                        ) {
                            items(logLines) { line ->
                                Text(
                                    text = line.ifEmpty { " " },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    color = Color(0xFFE6DEFF),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        enabled = logRunning,
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.script_input_hint)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { sendInput() }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            disabledTextColor = Color(0xFF8FA3D9),
                            focusedBorderColor = Color(0xFF8B5CF6),
                            unfocusedBorderColor = Color(0xFF4A5FA5),
                            focusedContainerColor = Color(0xFF120B24),
                            unfocusedContainerColor = Color(0xFF120B24),
                            disabledContainerColor = Color(0xFF120B24),
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { sendInput() },
                        enabled = logRunning && inputText.isNotEmpty(),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.height(56.dp),
                    ) {
                        Text(stringResource(R.string.script_input_send), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.terminal),
                        fontWeight = FontWeight.Bold,
                    )
                },
                actions = {
                    IconButton(onClick = { scriptPicker.launch(arrayOf("*/*")) }) {
                        Icon(
                            Icons.Filled.Add,
                            contentDescription = stringResource(R.string.script_add),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                ),
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isRoot == false) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(R.string.terminal_no_root),
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // Current script + one-tap execute.
            item {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = Color(0xFF16306E).copy(alpha = 0.55f),
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth()
                        .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(24.dp)),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            stringResource(R.string.script_current),
                            fontSize = 13.sp,
                            color = Color(0xFFB9C8F2),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            selected?.name ?: stringResource(R.string.script_empty),
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (selected != null) {
                            Text(
                                selected.path,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = Color(0xFFB9C8F2),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = { selected?.let { runScript(it) } },
                            enabled = selected != null && !logRunning,
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.script_onekey),
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp,
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        stringResource(R.string.script_saved),
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                    TextButton(onClick = { scriptPicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.script_add))
                    }
                }
            }

            if (scripts.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = Color(0xFF16306E).copy(alpha = 0.40f),
                            contentColor = Color.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(R.string.script_empty),
                            modifier = Modifier.padding(16.dp),
                            color = Color(0xFFB9C8F2),
                        )
                    }
                }
            }

            items(scripts, key = { it.path }) { script ->
                val isSelected = script.path == selected?.path
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = Color(0xFF16306E)
                            .copy(alpha = if (isSelected) 0.65f else 0.40f),
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth()
                        .then(
                            if (isSelected) {
                                Modifier.border(
                                    1.dp,
                                    Color.White.copy(alpha = 0.45f),
                                    RoundedCornerShape(20.dp),
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clickable { select(script) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Description,
                            contentDescription = null,
                            tint = Color(0xFFB9C8F2),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                script.name,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                script.path,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = Color(0xFFB9C8F2),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = { runScript(script) },
                            enabled = !logRunning,
                        ) {
                            Icon(
                                Icons.Filled.PlayArrow,
                                contentDescription = stringResource(R.string.run_script),
                            )
                        }
                        IconButton(onClick = { deleteScript(script) }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = stringResource(R.string.script_delete),
                                tint = Color(0xFFB9C8F2),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}
