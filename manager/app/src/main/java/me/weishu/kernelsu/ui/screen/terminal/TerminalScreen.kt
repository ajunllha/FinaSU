package me.weishu.kernelsu.ui.screen.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.R
import me.weishu.kernelsu.data.autoreinstall.AutoReinstall
import me.weishu.kernelsu.ui.component.settings.SettingsColumn
import me.weishu.kernelsu.ui.component.settings.SettingsItem
import me.weishu.kernelsu.ui.util.awaitRootShell

/**
 * Terminal page: shows the deployed listener script, runs shell commands as
 * root, and lists saved .sh scripts under /data/adb for one-tap execution.
 * After every execution a dialog shows the output and exit code (copyable).
 * No log file is written.
 */
@Composable
fun TerminalPager(bottomInnerPadding: Dp, isCurrentPage: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var command by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var resultTitle by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf(false) }
    var showInput by remember { mutableStateOf(false) }
    var scripts by remember { mutableStateOf<List<String>>(emptyList()) }
    val config = remember { AutoReinstall.load(context) }
    val deployDir = AutoReinstall.deployDir(config)

    suspend fun runRoot(cmd: String): Pair<String, Int> = withContext(Dispatchers.IO) {
        runCatching {
            val stdout = ArrayList<String>()
            val stderr = ArrayList<String>()
            val result = awaitRootShell().newJob().add(cmd).to(stdout, stderr).exec()
            (stdout + stderr).joinToString("\n") to result.code
        }.getOrElse { (it.message ?: "error") to -1 }
    }

    fun execute(title: String, cmd: String) {
        if (running) return
        running = true
        scope.launch {
            val (out, code) = runRoot(cmd)
            output = if (out.isBlank()) "exit=$code" else "$out\nexit=$code"
            resultTitle = title
            running = false
        }
    }

    LaunchedEffect(isCurrentPage) {
        if (isCurrentPage) {
            val (listed, _) = runRoot(
                "ls /data/adb/*.sh /data/adb/*/*.sh 2>/dev/null; ls ${config.scriptDir}/*.sh 2>/dev/null"
            )
            scripts = listed.lines().map { it.trim() }.filter { it.endsWith(".sh") }.distinct()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomInnerPadding + 16.dp),
    ) {
        Text(
            text = stringResource(R.string.terminal_title),
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        SettingsColumn(
            content = listOf(
                {
                    SettingsItem(
                        headlineContent = { Text(stringResource(R.string.terminal_current_script)) },
                        supportingContent = { Text("$deployDir/listener.sh") },
                        onClick = { execute("listener.sh", "sh $deployDir/listener.sh reinstall") },
                    )
                },
            ),
        )
        // No resident input box: tapping 执行 pops the command
        // input dialog; confirming (or pressing enter) runs it as
        // root and shows output + exit code in the result dialog.
        Button(
            onClick = { showInput = true },
            enabled = !running,
            modifier = Modifier.padding(top = 12.dp),
        ) {
            Text(stringResource(if (running) R.string.terminal_running else R.string.terminal_run))
        }
        if (scripts.isNotEmpty()) {
            Text(
                text = stringResource(R.string.terminal_saved_scripts),
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
            )
            SettingsColumn(
                content = scripts.map { script ->
                    @Composable {
                        SettingsItem(
                            headlineContent = { Text(script.substringAfterLast('/')) },
                            supportingContent = { Text(script) },
                            onClick = { execute(script, "sh '$script'") },
                        )
                    }
                },
            )
        }
        if (output.isNotBlank()) {
            Text(
                text = output,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }

    if (showInput) {
        AlertDialog(
            onDismissRequest = { showInput = false },
            title = { Text(stringResource(R.string.terminal_command)) },
            text = {
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = { Text(stringResource(R.string.terminal_command)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (command.isNotBlank()) {
                                showInput = false
                                execute(command, command)
                            }
                        },
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (command.isNotBlank()) {
                            showInput = false
                            execute(command, command)
                        }
                    },
                    enabled = command.isNotBlank() && !running,
                ) {
                    Text(stringResource(R.string.terminal_run))
                }
            },
            dismissButton = {
                TextButton(onClick = { showInput = false }) {
                    Text(stringResource(R.string.terminal_close))
                }
            },
        )
    }

    val title = resultTitle
    if (title != null) {
        AlertDialog(
            onDismissRequest = { resultTitle = null },
            title = { Text(stringResource(R.string.terminal_result_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(title, fontFamily = FontFamily.Monospace)
                    Text(
                        output,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { resultTitle = null }) {
                    Text(stringResource(R.string.terminal_close))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("StarSU terminal", output))
                    },
                ) {
                    Text(stringResource(R.string.terminal_copy))
                }
            },
        )
    }
}
