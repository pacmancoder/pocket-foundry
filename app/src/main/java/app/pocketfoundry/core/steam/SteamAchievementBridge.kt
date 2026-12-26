package app.pocketfoundry.core.steam

import android.content.Context
import android.util.Log
import app.pocketfoundry.core.logs.ScreenLog
import app.pocketfoundry.core.runtime.ProcessEnvironment
import app.pocketfoundry.core.runtime.Sdl
import app.pocketfoundry.core.system.Cancel
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings
import app.pocketfoundry.core.system.TAG
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Receives length-framed binary achievement/stat events from `libpocketfoundry-steam.so`, filters out modded games,
 * persists vanilla IDs and stats to [Paths.achievementsQueue], and flushes them to Steam on a debounced background
 * thread without blocking Factorio.
 */
object SteamAchievementBridge {
    internal const val SOCKET_ENV = "POCKETFOUNDRY_STEAM"
    internal const val HEADER_SIZE = 2
    internal const val MAX_BODY_LEN = 256
    internal const val EVENT_UNLOCK = 1
    internal const val EVENT_STAT = 2
    internal const val MODE_UNKNOWN = 0
    internal const val MODE_VANILLA = 1
    internal const val MODE_MODDED = 2
    internal const val DEBOUNCE_MS = 1_500L

    // Matches Factorio 2.1's ModManager::isVanillaMod (verified on 2.1.28 arm64).
    internal val VANILLA_MODS = setOf("base", "core", "elevated-rails", "quality", "recycler", "space-age")
    private val ID_PATTERN = Regex("[A-Za-z0-9_.-]{1,128}")

    enum class ModMode { VANILLA, MODDED, UNKNOWN }

    sealed interface Event {
        val mode: ModMode

        data class Unlock(override val mode: ModMode, val id: String) : Event
        data class Stat(override val mode: ModMode, val name: String, val value: Int) : Event
    }

    private class ActiveFlush(val cancel: Cancel, val finished: CountDownLatch = CountDownLatch(1))

    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pocketfoundry-achievements").apply { isDaemon = true }
    }
    private var generation = 0L
    private var scheduled: ScheduledFuture<*>? = null
    private var activeFlush: ActiveFlush? = null
    private var deferredWhileSyncing = false

    fun processEnvironment(context: Context, paths: Paths): ProcessEnvironment =
        processEnvironment(paths, Settings(context).steamAchievements)

    internal fun processEnvironment(paths: Paths, enabled: Boolean): ProcessEnvironment =
        if (enabled && paths.steamAchievements.exists()) {
            ProcessEnvironment(
                variables = mapOf(SOCKET_ENV to paths.steamSocket.path),
                preloads = listOf(paths.steamAchievements.path),
            )
        } else {
            ProcessEnvironment.EMPTY
        }

    fun environment(context: Context, paths: Paths): Map<String, String> =
        processEnvironment(context, paths).toMap()

    internal fun environment(paths: Paths, enabled: Boolean): Map<String, String> =
        processEnvironment(paths, enabled).toMap()

    fun start(context: Context) {
        val app = context.applicationContext
        val paths = Paths(app)
        Sdl.serve(paths.steamSocket) { client ->
            val input = client.inputStream
            while (true) {
                val frame = readFrame(input) ?: break
                onFrame(app, frame)
            }
        }
    }

    /** Reads one 2-byte LE length-prefixed binary frame, returning null on clean EOF at a frame boundary. */
    internal fun readFrame(input: InputStream): ByteArray? {
        val header = ByteArray(HEADER_SIZE)
        val first = input.read()
        if (first < 0) return null
        header[0] = first.toByte()
        val second = input.read()
        if (second < 0) throw EOFException("Truncated achievement frame header")
        header[1] = second.toByte()
        val bodyLen = (header[0].toInt() and 0xFF) or ((header[1].toInt() and 0xFF) shl 8)
        if (bodyLen < 3 || bodyLen > MAX_BODY_LEN) {
            throw IOException("Invalid achievement frame length: $bodyLen")
        }
        val body = ByteArray(bodyLen)
        var offset = 0
        while (offset < bodyLen) {
            val read = input.read(body, offset, bodyLen - offset)
            if (read < 0) throw EOFException("Truncated achievement frame body")
            offset += read
        }
        return body
    }

    internal fun parseFrame(body: ByteArray): Event? {
        if (body.size < 3) return null
        val kind = body[0].toInt() and 0xFF
        val mode = when (body[1].toInt() and 0xFF) {
            MODE_UNKNOWN -> ModMode.UNKNOWN
            MODE_VANILLA -> ModMode.VANILLA
            MODE_MODDED -> ModMode.MODDED
            else -> return null
        }
        return when (kind) {
            EVENT_UNLOCK -> {
                val id = String(body, 2, body.size - 2, Charsets.UTF_8)
                if (!id.matches(ID_PATTERN)) return null
                Event.Unlock(mode, id)
            }
            EVENT_STAT -> {
                if (body.size < 7) return null
                val value = (body[2].toInt() and 0xFF) or
                    ((body[3].toInt() and 0xFF) shl 8) or
                    ((body[4].toInt() and 0xFF) shl 16) or
                    ((body[5].toInt() and 0xFF) shl 24)
                val name = String(body, 6, body.size - 6, Charsets.UTF_8)
                if (!name.matches(ID_PATTERN)) return null
                Event.Stat(mode, name, value)
            }
            else -> null
        }
    }

    /** Conservative fallback when the hook didn't observe Factorio's `stat("achievements*.dat")` call. */
    internal fun hasNonVanillaMods(modsDir: File): Boolean {
        val modList = File(modsDir, "mod-list.json")
        if (!modList.isFile) {
            return modsDir.listFiles().orEmpty().any { entry ->
                (entry.isFile && entry.extension.equals("zip", ignoreCase = true)) ||
                    (entry.isDirectory && File(entry, "info.json").isFile)
            }
        }
        return runCatching {
            val mods = JSONObject(modList.readText(Charsets.UTF_8)).getJSONArray("mods")
            for (i in 0 until mods.length()) {
                val entry = mods.getJSONObject(i)
                if (entry.optBoolean("enabled", true) && entry.optString("name") !in VANILLA_MODS) {
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(true)
    }

    internal fun onFrame(context: Context, body: ByteArray) {
        val app = context.applicationContext
        onFrame(
            body = body,
            paths = Paths(app),
            enabled = Settings(app).steamAchievements,
            log = { message ->
                Log.i(TAG, message)
                ScreenLog.add(message)
            },
            scheduleFlush = { scheduleFlush(app) },
        )
    }

    internal fun onFrame(
        body: ByteArray,
        paths: Paths,
        enabled: Boolean,
        log: (String) -> Unit = { Log.i(TAG, it) },
        scheduleFlush: () -> Unit = {},
    ): Boolean {
        val event = parseFrame(body) ?: return false
        if (!enabled) return false
        if (event.mode == ModMode.MODDED || (event.mode == ModMode.UNKNOWN && hasNonVanillaMods(paths.mods))) {
            if (event is Event.Unlock) {
                log("Steam achievements: skipped modded achievement ${event.id}")
            }
            return false
        }
        when (event) {
            is Event.Unlock -> {
                AchievementQueue.enqueue(paths.achievementsQueue, event.id)
                log("Steam achievements: unlocked ${event.id}")
                scheduleFlush()
            }
            is Event.Stat -> {
                if (!AchievementQueue.enqueueStat(paths.achievementsQueue, event.name, event.value)) return false
                scheduleFlush()
            }
        }
        return true
    }

    /** Cancels queued and active live flushes without blocking the caller (safe from the UI thread). */
    fun cancelPending() {
        val toCancel = synchronized(lock) {
            generation++
            deferredWhileSyncing = false
            scheduled?.cancel(false)
            scheduled = null
            activeFlush?.cancel
        }
        // Cancel::ask runs SteamConnection.close(); keep network teardown off the UI thread.
        if (toCancel != null) {
            thread(name = "pocketfoundry-ach-cancel", isDaemon = true) { toCancel.ask() }
        }
    }

    /** Cancels any pending or active live flush and waits up to [ms] ms for it to finish. */
    fun stopWithin(ms: Long) {
        val active = synchronized(lock) {
            generation++
            deferredWhileSyncing = false
            scheduled?.cancel(false)
            scheduled = null
            activeFlush
        } ?: return
        active.cancel.ask()
        active.finished.await(ms, TimeUnit.MILLISECONDS)
    }

    /** Schedules a flush if an earlier live flush was deferred because [SteamSync] was running (no disk I/O). */
    fun resumeDeferred(context: Context) {
        val shouldResume = synchronized(lock) {
            if (!deferredWhileSyncing) false
            else {
                deferredWhileSyncing = false
                true
            }
        }
        if (shouldResume) scheduleFlush(context.applicationContext)
    }

    internal fun scheduleWith(task: (Long) -> Unit, delayMs: Long = DEBOUNCE_MS): Long = synchronized(lock) {
        val gen = ++generation
        scheduled?.cancel(false)
        scheduled = executor.schedule({
            synchronized(lock) {
                if (generation != gen) return@schedule
                scheduled = null
            }
            task(gen)
        }, delayMs, TimeUnit.MILLISECONDS)
        gen
    }

    internal fun pendingScheduled(): Boolean = synchronized(lock) { scheduled != null }

    private fun scheduleFlush(app: Context) {
        scheduleWith({ gen -> flushLive(app, gen) }, DEBOUNCE_MS)
    }

    /**
     * Runs on the `pocketfoundry-achievements` daemon thread after the debounce delay, never blocking Factorio,
     * the Unix socket acceptor thread, or the UI thread. Does not renew or mutate [SteamState].
     */
    private fun flushLive(context: Context, gen: Long) {
        if (!Settings(context).steamAchievements) return
        val state = SteamState.of(context)
        if (state.account == null) return
        val paths = Paths(context)
        if (AchievementQueue.read(paths.achievementsQueue).isEmpty) return

        val active = ActiveFlush(Cancel())
        val deferBeforeLock = synchronized(lock) {
            if (generation != gen) return
            if (SteamSync.running) {
                deferredWhileSyncing = true
                true
            } else {
                deferredWhileSyncing = false
                activeFlush = active
                false
            }
        }
        if (deferBeforeLock) {
            if (!SteamSync.running) resumeDeferred(context)
            return
        }
        var deferredInsideLock = false
        try {
            synchronized(AchievementSync.flushLock) {
                if (active.cancel.asked || !Settings(context).steamAchievements) return
                if (SteamSync.running) {
                    synchronized(lock) {
                        if (generation == gen) {
                            deferredWhileSyncing = true
                            deferredInsideLock = true
                        }
                    }
                    return
                }
                val account = state.account ?: return
                if (AchievementQueue.read(paths.achievementsQueue).isEmpty) return
                SteamConnection(active.cancel).use { steam ->
                    steam.logOn(account, state.loginId, renew = false)
                    val outcome = AchievementSync.flushQueue(paths.achievementsQueue, steam, active.cancel)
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
            if (!active.cancel.asked) {
                Log.w(TAG, "Steam achievement unlock refused: ${e.result}")
                if (e.again) {
                    ScreenLog.add("Steam achievements waiting: sign in to Steam again")
                }
            }
        } catch (e: Exception) {
            if (!active.cancel.asked) {
                Log.w(TAG, "Steam achievement unlock deferred to next sync", e)
            }
        } finally {
            synchronized(lock) {
                if (activeFlush === active) activeFlush = null
            }
            active.finished.countDown()
            if (deferredInsideLock && !SteamSync.running && !active.cancel.asked) {
                resumeDeferred(context)
            }
        }
    }
}
