package me.weishu.kernelsu.ui.screen.terminal

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * StarSU shell helper: root via ksud debug su / su, plain sh fallback.
 *
 * BakaSU's `ksud debug su` accepts no `-c` (only `-g`): it grants root and
 * execs an interactive `sh`, so commands must be fed through stdin.
 */
object EasySuShell {
    @Volatile private var cachedRoot: Boolean? = null

    @Volatile private var cachedRootAt: Long = 0L

    @Volatile private var rootViaKsud: Boolean = false

    private const val RC_MARKER = "__EASYSU_RC__:"

    private const val MAX_OUTPUT_CHARS = 2 * 1024 * 1024

    fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    private fun ksudPath(context: Context): String? {
        val f = File(context.applicationInfo.nativeLibraryDir, "libksud.so")
        return if (f.isFile) f.absolutePath else null
    }

    /** Run [cmd], optionally feeding [stdin]; returns exit code to merged output. */
    private fun runProcess(
        cmd: List<String>,
        stdin: String? = null,
        timeoutSeconds: Long = 0,
    ): Pair<Int, String> {
        val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(output) {
                        // Cap captured output so a huge listing cannot OOM the UI.
                        if (output.length < MAX_OUTPUT_CHARS) output.appendLine(line)
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        runCatching {
            process.outputStream.bufferedWriter().use { writer ->
                if (stdin != null) writer.write(stdin)
            }
        }
        val finished = if (timeoutSeconds > 0) {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } else {
            process.waitFor()
            true
        }
        if (!finished) {
            process.destroyForcibly()
            reader.join(1000)
            return -1 to synchronized(output) { output.toString() }
        }
        reader.join(2000)
        return process.exitValue() to synchronized(output) { output.toString() }
    }

    /** Feed [command] to an interactive root shell (ksud debug su) via stdin. */
    private fun execViaKsud(
        ksud: String,
        command: String,
        timeoutSeconds: Long = 0,
    ): Pair<Int, String>? {
        val script = command + "\n__easysu_rc=\$?\necho $RC_MARKER\$__easysu_rc\n" +
            "exit \$__easysu_rc\n"
        val (code, output) = runCatching {
            runProcess(listOf(ksud, "debug", "su"), stdin = script, timeoutSeconds = timeoutSeconds)
        }.getOrNull() ?: return null
        val markerIndex = output.lastIndexOf(RC_MARKER)
        if (markerIndex < 0) return null
        val rc = output.substring(markerIndex + RC_MARKER.length)
            .lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: code
        return rc to output.substring(0, markerIndex)
    }

    @Synchronized
    fun isRoot(context: Context): Boolean {
        // Cache success forever; re-probe failure after a short TTL so a
        // later grant is picked up without probing on every refresh.
        cachedRoot?.let {
            if (it || System.currentTimeMillis() - cachedRootAt < 30_000) return it
        }
        val result = runCatching {
            val ksud = ksudPath(context)
            val viaKsud = ksud?.let { execViaKsud(it, "id -u", timeoutSeconds = 5) }
            when {
                viaKsud != null -> {
                    rootViaKsud = viaKsud.second.trim() == "0"
                    rootViaKsud
                }
                else -> {
                    val (code, output) = runCatching {
                        runProcess(listOf("su", "-c", "id -u"), timeoutSeconds = 5)
                    }.getOrDefault(-1 to "")
                    code == 0 && output.trim() == "0"
                }
            }
        }.getOrDefault(false)
        cachedRoot = result
        cachedRootAt = System.currentTimeMillis()
        return result
    }

    /** Start an interactive shell process (root if available, else sh). */
    fun startInteractive(context: Context): Process {
        val candidates = mutableListOf<List<String>>()
        if (isRoot(context)) {
            ksudPath(context)?.let { candidates.add(listOf(it, "debug", "su")) }
            candidates.add(listOf("su"))
        }
        candidates.add(listOf("sh"))
        var last: Throwable? = null
        for (cmd in candidates) {
            try {
                val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
                // Root wrappers exit immediately when root is unavailable.
                Thread.sleep(200)
                if (process.isAlive || cmd == candidates.last()) return process
                runCatching { process.destroyForcibly() }
            } catch (e: Throwable) {
                last = e
            }
        }
        throw last ?: IllegalStateException("no shell")
    }

    /** Run one command, return exit code to merged output. */
    fun exec(context: Context, command: String): Pair<Int, String> {
        if (isRoot(context)) {
            // Only use the ksud channel when the probe proved it works.
            // Trying it otherwise could execute the command and then, on a
            // missing marker, rerun it via su (double execution).
            if (rootViaKsud) {
                ksudPath(context)?.let { ksud ->
                    execViaKsud(ksud, command)?.let { return it }
                    // Missing marker: the command exited the shell itself.
                    return 0 to ""
                }
            }
            // Root is known to work via su; never fall through to plain sh,
            // which would rerun a command that may already have executed.
            return runCatching { runProcess(listOf("su", "-c", command)) }
                .getOrDefault(-1 to "exec failed")
        }
        return runCatching {
            runProcess(listOf("sh", "-c", command))
        }.getOrDefault(-1 to "exec failed")
    }

    /**
     * Start [command] as a streaming process (merged stdout/stderr) so the
     * caller can show output live and stop it. Root when available, else
     * plain sh. The ksud channel is only used when the probe proved it.
     */
    fun startCommand(context: Context, command: String): Process {
        if (isRoot(context)) {
            if (rootViaKsud) {
                ksudPath(context)?.let { ksud ->
                    val process = ProcessBuilder(listOf(ksud, "debug", "su"))
                        .redirectErrorStream(true).start()
                    // One line: script inherits stdin, so input typed in the
                    // log sheet reaches the script; shell exits right after.
                    runCatching {
                        val writer = process.outputStream.bufferedWriter()
                        writer.write(command + "; exit \$?")
                        writer.newLine()
                        writer.flush()
                    }
                    return process
                }
            }
            return ProcessBuilder(listOf("su", "-c", command))
                .redirectErrorStream(true).start()
        }
        return ProcessBuilder(listOf("sh", "-c", command))
            .redirectErrorStream(true).start()
    }
}
