package app.pocketfoundry.core.runtime

import android.content.Context
import android.util.Log
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.TAG
import app.pocketfoundry.core.system.isDebuggable
import java.io.File

object DebugEnv {
    fun read(context: Context, process: String): Map<String, String> =
        read(Paths(context).debugEnv, context.isDebuggable, process)
            .also { if (it.isNotEmpty()) Log.i(TAG, "debug.env for $process: $it") }

    fun environment(context: Context, process: String): ProcessEnvironment =
        environment(Paths(context).debugEnv, context.isDebuggable, process)
            .also { if (!it.isEmpty()) Log.i(TAG, "debug.env for $process: $it") }

    internal fun environment(file: File, debuggable: Boolean, process: String): ProcessEnvironment =
        if (!debuggable || !file.exists()) ProcessEnvironment.EMPTY else parseEnvironment(file.readLines(), process)

    internal fun read(file: File, debuggable: Boolean, process: String): Map<String, String> =
        if (!debuggable || !file.exists()) emptyMap() else parse(file.readLines(), process)

    internal fun parse(lines: List<String>, process: String): Map<String, String> {
        val line = Regex("${Regex.escape(process)}\\.([^=]*)=(.*)")
        return lines.mapNotNull { line.matchEntire(it.trim())?.destructured }.associate { (key, value) -> key to value }
    }

    internal fun parseEnvironment(lines: List<String>, process: String): ProcessEnvironment {
        val line = Regex("${Regex.escape(process)}\\.([^=]*)=(.*)")
        val vars = LinkedHashMap<String, String>()
        val preloads = LinkedHashSet<String>()
        for (raw in lines) {
            val (key, value) = line.matchEntire(raw.trim())?.destructured ?: continue
            if (key == ProcessEnvironment.LD_PRELOAD) {
                preloads.addAll(ProcessEnvironment.splitPreloadValue(value))
            } else {
                vars[key] = value
            }
        }
        return ProcessEnvironment(vars, preloads.toList())
    }
}
