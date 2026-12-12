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

    @Volatile private var rootViaKsud: Boolean = false

    private const val RC_MARKER = "__EASYSU_RC__:"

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
                    synchronized(output) { output.appendLine(line) }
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
    private fun execViaKsud(ksud: String, command: String): Pair<Int, String>? {
        val script = command + "\n__easysu_rc=\$?\necho $RC_MARKER\$__easysu_rc\n" +
            "exit \$__easysu_rc\n"
        val (code, output) = runCatching {
            runProcess(listOf(ksud, "debug", "su"), stdin = script)
        }.getOrNull() ?: return null
        val markerIndex = output.lastIndexOf(RC_MARKER)
        if (markerIndex < 0) return null
        val rc = output.substring(markerIndex + RC_MARKER.length)
            .lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: code
        return rc to output.substring(0, markerIndex)
    }

    fun isRoot(context: Context): Boolean {
        cachedRoot?.let { return it }
        val result = runCatching {
            val ksud = ksudPath(context)
            val viaKsud = ksud?.let { execViaKsud(it, "id -u") }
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
            } catch (e: Throwable) {
                last = e
            }
        }
        throw last ?: IllegalStateException("no shell")
    }

    /** Run one command, return exit code to merged output. */
    fun exec(context: Context, command: String): Pair<Int, String> {
        if (isRoot(context)) {
            ksudPath(context)?.let { ksud ->
                execViaKsud(ksud, command)?.let { return it }
                // ksud root is known to work; a missing marker means the
                // command itself exited the shell, so do not rerun it.
                if (rootViaKsud) return 0 to ""
            }
            runCatching { return runProcess(listOf("su", "-c", command)) }
        }
        return runCatching {
            runProcess(listOf("sh", "-c", command))
        }.getOrDefault(-1 to "exec failed")
    }
}
