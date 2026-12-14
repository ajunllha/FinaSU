package me.weishu.kernelsu.ui.screen.terminal

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
 * Output is shown on screen only; no log file is written.
 */
@Composable
fun TerminalPager(bottomInnerPadding: PaddingValues, isCurrentPage: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var command by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var scripts by remember { mutableStateOf<List<String>>(emptyList()) }
    val config = remember { AutoReinstall.load(context) }
    val deployDir = AutoReinstall.deployDir(config)

    suspend fun runRoot(cmd: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val stdout = ArrayList<String>()
            val stderr = ArrayList<String>()
            val result = awaitRootShell().newJob().add(cmd).to(stdout, stderr).exec()
            (stdout + stderr).joinToString("\n").ifBlank { "exit=${result.code}" }
        }.getOrElse { it.message ?: "error" }
    }

    LaunchedEffect(isCurrentPage) {
        if (isCurrentPage) {
            val listed = runRoot(
                "ls /data/adb/*.sh /data/adb/*/*.sh 2>/dev/null; ls ${config.scriptDir}/*.sh 2>/dev/null"
            )
            scripts = listed.lines().map { it.trim() }.filter { it.endsWith(".sh") }.distinct()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomInnerPadding.calculateBottomPadding() + 16.dp),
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
                        onClick = {
                            scope.launch { output = runRoot("sh $deployDir/listener.sh reinstall") }
                        },
                    )
                },
            ),
        )
        OutlinedTextField(
            value = command,
            onValueChange = { command = it },
            label = { Text(stringResource(R.string.terminal_command)) },
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            singleLine = false,
        )
        Button(
            onClick = {
                if (command.isNotBlank()) scope.launch { output = runRoot(command) }
            },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text(stringResource(R.string.terminal_run))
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
                            onClick = { scope.launch { output = runRoot("sh '$script'") } },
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
}
