package app.pocketfoundry.core.steam

import android.content.Context
import android.util.Log
import app.pocketfoundry.core.logs.ScreenLog
import app.pocketfoundry.core.runtime.Sdl
import app.pocketfoundry.core.system.Cancel
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings
import app.pocketfoundry.core.system.TAG
import `in`.dragonbra.javasteam.enums.EResult
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Receives achievement unlock events from `libpocketfoundry-steam.so`, filters out modded games, persists vanilla
 * achievement IDs to [Paths.achievementsQueue], and flushes them to Steam on a short debounce without blocking Factorio.
 */
object SteamAchievementBridge {
    internal const val SOCKET_ENV = "POCKETFOUNDRY_STEAM"
    internal const val DEBOUNCE_MS = 1_500L
    internal val VANILLA_MODS = setOf("base", "core", "elevated-rails", "quality", "recycler", "space-age")
    private val ID_PATTERN = Regex("[A-Za-z0-9_.-]{1,128}")

    enum class ModMode { VANILLA, MODDED, UNKNOWN }

    data class Event(val mode: ModMode, val id: String)

    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pocketfoundry-achievements").apply { isDaemon = true }
    }
    private var scheduled: ScheduledFuture<*>? = null
    @Volatile private var activeCancel: Cancel? = null

    fun environment(context: Context, paths: Paths): Map<String, String> =
        environment(paths, Settings(context).steamAchievements)

    internal fun environment(paths: Paths, enabled: Boolean): Map<String, String> =
        if (enabled && paths.steamAchievements.exists()) {
            mapOf("LD_PRELOAD" to paths.steamAchievements.path, SOCKET_ENV to paths.steamSocket.path)
        } else {
            emptyMap()
        }

    fun start(context: Context) {
        val app = context.applicationContext
        val paths = Paths(app)
        Sdl.serve(paths.steamSocket) { client ->
            val reader = client.inputStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = reader.readLine() ?: break
                onLine(app, line)
            }
        }
    }

    internal fun parseEvent(line: String): Event? {
        val parts = line.trim().split(' ')
        if (parts.size != 3 || parts[0] != "U") return null
        val mode = when (parts[1]) {
            "V" -> ModMode.VANILLA
            "M" -> ModMode.MODDED
            "U" -> ModMode.UNKNOWN
            else -> return null
        }
        val id = parts[2]
        if (!id.matches(ID_PATTERN)) return null
        return Event(mode, id)
    }

    /** Conservative fallback when the hook didn't observe Factorio's `stat("achievements*.dat")` call. */
    internal fun hasNonVanillaMods(modsDir: File): Boolean {
        val modList = File(modsDir, "mod-list.json")
        if (!modList.isFile) {
            return modsDir.listFiles().orEmpty().any { it.isFile && it.extension.equals("zip", ignoreCase = true) }
        }
        return runCatching {
            val mods = JSONObject(modList.readText(Charsets.UTF_8)).getJSONArray("mods")
            for (i in 0 until mods.length()) {
                val entry = mods.getJSONObject(i)
                if (entry.optBoolean("enabled", false) && entry.optString("name") !in VANILLA_MODS) {
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(true)
    }

    internal fun onLine(context: Context, line: String) {
        val app = context.applicationContext
        onLine(
            line = line,
            paths = Paths(app),
            enabled = Settings(app).steamAchievements,
            log = { message ->
                Log.i(TAG, message)
                ScreenLog.add(message)
            },
            scheduleFlush = { scheduleFlush(app) },
        )
    }

    internal fun onLine(
        line: String,
        paths: Paths,
        enabled: Boolean,
        log: (String) -> Unit = { Log.i(TAG, it) },
        scheduleFlush: () -> Unit = {},
    ): Boolean {
        val event = parseEvent(line) ?: return false
        if (!enabled) return false
        if (event.mode == ModMode.MODDED || (event.mode == ModMode.UNKNOWN && hasNonVanillaMods(paths.mods))) {
            log("Steam achievements: skipped modded achievement ${event.id}")
            return false
        }
        AchievementQueue.enqueue(paths.achievementsQueue, event.id)
        log("Steam achievements: unlocked ${event.id}")
        scheduleFlush()
        return true
    }

    fun cancelPending() {
        val toCancel = synchronized(lock) {
            scheduled?.cancel(false)
            scheduled = null
            activeCancel
        }
        toCancel?.ask()
    }

    private fun scheduleFlush(app: Context) {
        synchronized(lock) {
            scheduled?.cancel(false)
            scheduled = executor.schedule({
                synchronized(lock) { scheduled = null }
                flushLive(app)
            }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flushLive(context: Context) {
        if (!Settings(context).steamAchievements) return
        val state = SteamState.of(context)
        val account = state.account ?: return
        if (SteamSync.running) return
        val paths = Paths(context)
        if (AchievementQueue.read(paths.achievementsQueue).isEmpty()) return

        val cancel = Cancel()
        synchronized(lock) { activeCancel = cancel }
        try {
            synchronized(AchievementSync.flushLock) {
                if (cancel.asked || SteamSync.running || !Settings(context).steamAchievements) return
                if (AchievementQueue.read(paths.achievementsQueue).isEmpty()) return
                SteamConnection(cancel).use { steam ->
                    state.account = steam.logOn(account, state.loginId)
                    state.save()
                    val outcome = AchievementSync.flushQueue(paths.achievementsQueue, steam, cancel)
                    if (outcome.unlocked.isNotEmpty()) {
                        val message = "Steam: unlocked ${outcome.unlocked.joinToString(", ")}"
                        Log.i(TAG, message)
                        ScreenLog.add(message)
                    }
                    outcome.warning?.let { warning ->
                        Log.w(TAG, warning)
                        ScreenLog.add(warning)
                    }
                }
            }
        } catch (e: SteamRefused) {
            if (!cancel.asked) {
                Log.w(TAG, "Steam achievement unlock refused: ${e.result}")
                if (e.again && e.result != EResult.Fail) {
                    ScreenLog.add("Steam achievements waiting: sign in to Steam again")
                }
            }
        } catch (e: Exception) {
            if (!cancel.asked) {
                Log.w(TAG, "Steam achievement unlock deferred to next sync", e)
            }
        } finally {
            synchronized(lock) {
                if (activeCancel === cancel) activeCancel = null
            }
        }
    }
}
