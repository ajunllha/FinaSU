package me.weishu.kernelsu.ui.screen.terminal

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.component.easySuGradientBorder
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_LINES = 2000
private const val MAX_LINE_LENGTH = 4000
private const val MAX_HISTORY = 100

private data class TermLine(val text: String, val isCommand: Boolean = false)

private class TerminalSession {
    var process: Process? = null
    var writer: BufferedWriter? = null

    @Volatile
    var generation: Int = 0

    fun destroy() {
        generation++
        runCatching { writer?.close() }
        runCatching { process?.destroyForcibly() }
        writer = null
        process = null
    }
}

/** StarSU terminal page with terminal / file-manager tabs. */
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
    val scope = rememberCoroutineScope()
    val session = remember { TerminalSession() }
    val lines = remember { mutableStateListOf<TermLine>() }
    val history = remember { mutableStateListOf<String>() }
    var historyIndex by remember { mutableIntStateOf(-1) }
    var input by remember { mutableStateOf("") }
    var isRoot by remember { mutableStateOf<Boolean?>(null) }
    var running by remember { mutableStateOf(false) }
    var confirmScript by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    fun appendLine(text: String, isCommand: Boolean = false) {
        lines.add(TermLine(text.take(MAX_LINE_LENGTH), isCommand))
        while (lines.size > MAX_LINES) lines.removeAt(0)
    }

    fun startSession() {
        session.destroy()
        val gen = session.generation
        scope.launch(Dispatchers.IO) {
            val root = EasySuShell.isRoot(context)
            withContext(Dispatchers.Main) { isRoot = root }
            runCatching {
                val process = EasySuShell.startInteractive(context)
                if (session.generation != gen) {
                    // A newer session (or dispose) won; do not leak this shell.
                    runCatching { process.destroyForcibly() }
                    return@launch
                }
                session.process = process
                session.writer = BufferedWriter(OutputStreamWriter(process.outputStream))
                withContext(Dispatchers.Main) {
                    appendLine(if (root) "StarSU terminal (root)" else "StarSU terminal (shell)")
                }
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (session.generation == gen) {
                        scope.launch(Dispatchers.Main) { appendLine(line) }
                    }
                }
            }.onFailure { e ->
                scope.launch(Dispatchers.Main) { appendLine("shell failed: ${e.message}") }
            }
            if (session.generation == gen) {
                scope.launch(Dispatchers.Main) { running = false }
            }
        }
    }

    fun sendCommand(command: String) {
        val cmd = command.trim()
        if (cmd.isEmpty()) return
        if (history.lastOrNull() != cmd) {
            history.add(cmd)
            while (history.size > MAX_HISTORY) history.removeAt(0)
        }
        historyIndex = -1
        appendLine((if (isRoot == true) "# " else "$ ") + cmd, isCommand = true)
        running = true
        scope.launch(Dispatchers.IO) {
            if (session.writer == null || session.process?.isAlive != true) {
                withContext(Dispatchers.Main) { startSession() }
            }
            // Wait for the (re)started shell instead of dropping the command
            // after a fixed sleep; root probing can take seconds.
            var waitedMs = 0
            while ((session.writer == null || session.process?.isAlive != true) &&
                waitedMs < 10_000
            ) {
                Thread.sleep(100)
                waitedMs += 100
            }
            val writer = session.writer
            if (writer == null || session.process?.isAlive != true) {
                scope.launch(Dispatchers.Main) {
                    appendLine("shell not ready, command not sent: $cmd")
                }
            } else {
                runCatching {
                    writer.apply {
                        write(cmd)
                        newLine()
                        flush()
                    }
                }.onFailure { e ->
                    scope.launch(Dispatchers.Main) { appendLine("write failed: ${e.message}") }
                }
            }
            scope.launch(Dispatchers.Main) { running = false }
        }
    }

    LaunchedEffect(Unit) { startSession() }
    DisposableEffect(Unit) { onDispose { session.destroy() } }

    LaunchedEffect(pendingScript) {
        val script = pendingScript ?: return@LaunchedEffect
        onScriptConsumed()
        confirmScript = script
    }

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.lastIndex)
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
            val dir = File(context.cacheDir, "scripts").apply { mkdirs() }
            // DISPLAY_NAME is attacker-controlled: basename + sanitize so it
            // cannot escape the scripts dir, and never reuse a stale file.
            val safeName = File(name).name
                .replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
                .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "script.sh"
            val dest = File(dir, "${System.currentTimeMillis()}_$safeName")
            val copied = runCatching {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("cannot open picked script")
                input.use { inputStream ->
                    dest.outputStream().use { inputStream.copyTo(it) }
                }
                dest.length() > 0
            }.getOrDefault(false)
            if (!copied) {
                runCatching { dest.delete() }
                withContext(Dispatchers.Main) { appendLine("script copy failed: $safeName") }
                return@launch
            }
            withContext(Dispatchers.Main) { confirmScript = dest.absolutePath }
        }
    }

    confirmScript?.let { script ->
        AlertDialog(
            onDismissRequest = { confirmScript = null },
            title = { Text(stringResource(R.string.run_script)) },
            text = {
                Text(
                    stringResource(R.string.run_script_confirm, script),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmScript = null
                        sendCommand("sh ${EasySuShell.quote(script)}")
                    },
                ) { Text(stringResource(R.string.run_script)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmScript = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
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
                        Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.run_script))
                    }
                    IconButton(
                        onClick = {
                            appendLine("^C", isCommand = true)
                            startSession()
                        },
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = "Ctrl+C")
                    }
                    IconButton(onClick = { lines.clear() }) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = stringResource(R.string.terminal_clear))
                    }
                    IconButton(onClick = { startSession() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.terminal_restart))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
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
                        stringResource(R.string.terminal_no_root),
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .shadow(16.dp, RoundedCornerShape(24.dp), clip = false, ambientColor = Color(0xFF8B5CF6).copy(alpha = 0.25f), spotColor = Color(0xFFEC7FB8).copy(alpha = 0.20f))
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.verticalGradient(listOf(Color(0xFF211640), Color(0xFF171126))),
                    )
                    .easySuGradientBorder(RoundedCornerShape(24.dp)),
            ) {
                SelectionContainer {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                    ) {
                        items(lines) { line ->
                            Text(
                                text = line.text.ifEmpty { " " },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                color = if (line.isCommand) Color(0xFFF0A6D8) else Color(0xFFE6DEFF),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = {
                        if (history.isNotEmpty()) {
                            historyIndex = if (historyIndex < 0) {
                                history.lastIndex
                            } else {
                                (historyIndex - 1).coerceAtLeast(0)
                            }
                            input = history[historyIndex]
                        }
                    },
                    modifier = Modifier.size(36.dp),
                ) { Icon(Icons.Filled.KeyboardArrowUp, contentDescription = null) }
                IconButton(
                    onClick = {
                        if (historyIndex >= 0) {
                            historyIndex++
                            input = if (historyIndex > history.lastIndex) {
                                historyIndex = -1
                                ""
                            } else {
                                history[historyIndex]
                            }
                        }
                    },
                    modifier = Modifier.size(36.dp),
                ) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null) }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.terminal_input_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(20.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Send,
                        autoCorrectEnabled = false,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            sendCommand(input)
                            input = ""
                        },
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                    ),
                )
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = {
                        sendCommand(input)
                        input = ""
                    },
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.height(56.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
