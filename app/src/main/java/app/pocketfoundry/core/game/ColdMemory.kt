package app.pocketfoundry.core.game

import android.content.Context
import android.os.StatFs
import app.pocketfoundry.core.logs.ScreenLog
import app.pocketfoundry.core.runtime.ProcessEnvironment
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings

/**
 * The game's decoded sounds and fallback fonts go to files that leave its RAM once loaded (pocketfoundry-cold.c):
 * 360 MB of the base game, written once a start.
 */
object ColdMemory {
    fun processEnvironment(context: Context, paths: Paths): ProcessEnvironment {
        // Files a game that died left behind would only fill the storage.
        paths.coldFiles.deleteRecursively()
        if (!Settings(context).soundsOnStorage || !paths.coldMemory.exists()) return ProcessEnvironment.EMPTY
        if (!paths.coldFiles.mkdirs()) return ProcessEnvironment.EMPTY
        val free = runCatching { StatFs(paths.coldFiles.path).availableBytes }.getOrDefault(0L)
        return processEnvironment(paths, free).also { env ->
            if (env == ProcessEnvironment.EMPTY) {
                ScreenLog.add("sounds stay in memory: ${free shr 20} MB free on the storage, ${COLD_ROOM shr 20} needed")
            }
        }
    }

    internal fun processEnvironment(paths: Paths, freeBytes: Long): ProcessEnvironment =
        if (freeBytes < COLD_ROOM) ProcessEnvironment.EMPTY
        else ProcessEnvironment(
            variables = mapOf(COLD to paths.coldFiles.path),
            preloads = listOf(paths.coldMemory.path),
        )

    fun environment(context: Context, paths: Paths): Map<String, String> =
        processEnvironment(context, paths).toMap()

    internal fun environment(paths: Paths, freeBytes: Long): Map<String, String> =
        processEnvironment(paths, freeBytes).toMap()

    internal const val COLD = "POCKETFOUNDRY_COLD"
    /** The files plus room to spare: a write with the storage full would end the game. */
    internal const val COLD_ROOM = 1L shl 30
}
