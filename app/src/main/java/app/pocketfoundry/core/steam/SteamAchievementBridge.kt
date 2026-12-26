package app.pocketfoundry.core.steam

import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.pocketfoundry.core.logs.ScreenLog
import app.pocketfoundry.core.runtime.Sdl
import app.pocketfoundry.core.system.Cancel
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings
import app.pocketfoundry.core.system.TAG
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
    internal const val MAX_ID_LEN = 128
    internal const val UNLOCK_PREFIX_SIZE = 1
    internal const val STAT_PREFIX_SIZE = 5
    internal const val EVENT_UNLOCK = 1
    internal const val EVENT_STAT = 2
    internal const val DEBOUNCE_MS = 1_500L
    internal const val FAILURE_COOLDOWN_MS = 30_000L

    // Matches Factorio 2.1's ModManager::isVanillaMod (verified on 2.1.28 arm64).
    internal val VANILLA_MODS = setOf("base", "core", "elevated-rails", "quality", "recycler", "space-age")
    internal val ID_PATTERN = Regex("[A-Za-z0-9_.-]{1,$MAX_ID_LEN}")
    private val MOD_VERSION_SUFFIX = Regex("_[0-9]+\\.[0-9]+(\\.[0-9]+)*$")

    sealed interface Event {
        data class Unlock(val id: String) : Event
        data class Stat(val name: String, val value: Int) : Event
    }

    private class ActiveFlush(val cancel: Cancel, val finished: CountDownLatch = CountDownLatch(1))

    private const val THREAD_NAME = "pocketfoundry-achievements"

    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, THREAD_NAME).apply { isDaemon = true }
    }
    private var generation = 0L
    private var scheduled: ScheduledFuture<*>? = null
    private var activeFlush: ActiveFlush? = null
    private var deferredWhileSyncing = false
    private var refusedToken: String? = null
    private var cooldownUntilMs = 0L

    fun environment(context: Context, paths: Paths): Map<String, String> =
        environment(paths, Settings(context).steamAchievements)

    internal fun environment(paths: Paths, enabled: Boolean): Map<String, String> =
        if (enabled && paths.steamAchievements.exists()) {
            mapOf(
                "LD_PRELOAD" to paths.steamAchievements.path,
                SOCKET_ENV to paths.steamSocket.path,
            )
        } else {
            emptyMap()
        }

    fun start(context: Context) {
        val app = context.applicationContext
        val paths = Paths(app)
        Sdl.serve(paths.steamSocket) { client ->
            val input = client.inputStream
            while (true) {
                val frame = readFrame(input) ?: break
                // Offload disk I/O (mod-list.json + fsync) off the accept thread so burst events don't fill the socket backlog.
                executor.execute { onFrame(app, frame) }
            }
        }
    }

    /** Reads one 2-byte LE length-prefixed binary frame, returning null on clean EOF at a frame boundary. */
    internal fun readFrame(input: InputStream): ByteArray? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) throw EOFException("Truncated achievement frame header")
        val bodyLen = (first and 0xFF) or ((second and 0xFF) shl 8)
        if (bodyLen < 2 || bodyLen > MAX_BODY_LEN) {
            throw IOException("Invalid achievement frame length: $bodyLen")
        }
        val body = ByteArray(bodyLen)
        DataInputStream(input).readFully(body)
        return body
    }

    internal fun parseFrame(body: ByteArray): Event? {
        if (body.size < 2) return null
        return when (body[0].toInt() and 0xFF) {
            EVENT_UNLOCK -> {
                val id = String(body, UNLOCK_PREFIX_SIZE, body.size - UNLOCK_PREFIX_SIZE, Charsets.UTF_8)
                if (!id.matches(ID_PATTERN)) return null
                Event.Unlock(id)
            }
            EVENT_STAT -> {
                if (body.size <= STAT_PREFIX_SIZE) return null
                val value = ByteBuffer.wrap(body, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val name = String(body, STAT_PREFIX_SIZE, body.size - STAT_PREFIX_SIZE, Charsets.UTF_8)
                if (!name.matches(ID_PATTERN)) return null
                Event.Stat(name, value)
            }
            else -> null
        }
    }

    /**
     * Checks whether any non-vanilla mod is enabled. Intentionally re-reads `mods/mod-list.json` on every event
     * without caching because Factorio rewrites `mod-list.json` and restarts itself mid-session when the player
     * loads a modded save and syncs mods. Fails closed (`true`) if `mod-list.json` is unreadable or malformed.
     */
    internal fun hasNonVanillaMods(modsDir: File): Boolean {
        val modList = File(modsDir, "mod-list.json")
        if (modList.exists() && !modList.isFile) return true
        if (!modList.isFile) {
            if (!modsDir.exists()) return false
            val entries = modsDir.listFiles() ?: return true
            return entries.any { entry -> modNameFromEntry(entry) != null }
        }
        return runCatching {
            val text = modList.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val mods = JSONObject(text).getJSONArray("mods")
            val enabledByName = HashMap<String, Boolean>(mods.length())
            for (i in 0 until mods.length()) {
                val entry = mods.getJSONObject(i)
                val name = entry.optString("name")
                val enabled = entry.optBoolean("enabled", true)
                enabledByName[name] = enabled
                if (enabled && name !in VANILLA_MODS) return@runCatching true
            }
            val entries = modsDir.listFiles() ?: return@runCatching true
            entries.any { entry ->
                val modName = modNameFromEntry(entry) ?: return@any false
                modName !in VANILLA_MODS && enabledByName[modName] != false
            }
        }.getOrDefault(true)
    }

    private fun modNameFromEntry(entry: File): String? = when {
        entry.isFile && entry.extension.equals("zip", ignoreCase = true) ->
            entry.nameWithoutExtension.replace(MOD_VERSION_SUFFIX, "")
        entry.isDirectory && File(entry, "info.json").isFile ->
            runCatching {
                JSONObject(File(entry, "info.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
                    .optString("name").ifEmpty { null }
            }.getOrNull() ?: entry.name.replace(MOD_VERSION_SUFFIX, "")
        else -> null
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
        if (hasNonVanillaMods(paths.mods)) {
            if (event is Event.Unlock) {
                log("Steam achievements: skipped modded achievement ${event.id}")
            }
            return false
        }
        when (event) {
            is Event.Unlock -> {
                if (!AchievementQueue.enqueue(paths.achievementsQueue, event.id)) return false
                log("Steam achievements: queued ${event.id}")
                scheduleFlush()
            }
            is Event.Stat -> {
                if (!AchievementQueue.enqueueStat(paths.achievementsQueue, event.name, event.value)) return false
                scheduleFlush()
            }
        }
        return true
    }

    internal fun logOutcome(outcome: AchievementSync.Outcome) {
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

    /** Cancels queued and active live flushes without blocking the caller (safe from the UI thread). */
    fun cancelPending() {
        val toCancel = synchronized(lock) { cancelLocked()?.cancel }
        // Cancel::ask runs SteamConnection.close(); keep network teardown off the UI thread.
        if (toCancel != null) {
            thread(name = "pocketfoundry-ach-cancel", isDaemon = true) { toCancel.ask() }
        }
    }

    /** Cancels any pending or active live flush and waits up to [ms] ms for it to finish. */
    fun stopWithin(ms: Long) {
        val active = synchronized(lock) { cancelLocked() }
        if (active != null) {
            active.cancel.ask()
            active.finished.await(ms, TimeUnit.MILLISECONDS)
        }
        // Drain any already-accepted onFrame tasks so callers (e.g. SteamSync) see all previously received events.
        if (Thread.currentThread().name != THREAD_NAME) {
            runCatching { executor.submit {}.get(ms.coerceAtMost(1_000L), TimeUnit.MILLISECONDS) }
        }
    }

    private fun cancelLocked(): ActiveFlush? {
        generation++
        deferredWhileSyncing = false
        refusedToken = null
        cooldownUntilMs = 0L
        scheduled?.cancel(false)
        scheduled = null
        return activeFlush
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
        val paths = Paths(context)
        val pending = AchievementQueue.read(paths.achievementsQueue)
        if (pending.isEmpty) return
        val state = SteamState.of(context)
        val account = state.account
        if (account == null) {
            if (pending.achievements.isNotEmpty()) {
                Log.i(TAG, "Steam achievements: ${pending.achievements.size} queued, waiting for Steam sign-in")
            }
            return
        }

        val nowMs = SystemClock.elapsedRealtime()
        val active = ActiveFlush(Cancel())
        var skippedByBackoff = false
        val deferBeforeConnect = synchronized(lock) {
            if (generation != gen) return
            if (refusedToken == account.token || nowMs < cooldownUntilMs) {
                skippedByBackoff = true
                false
            } else if (SteamSync.running) {
                deferredWhileSyncing = true
                true
            } else {
                deferredWhileSyncing = false
                activeFlush = active
                false
            }
        }
        if (skippedByBackoff) {
            Log.i(TAG, "Steam achievements: deferring live flush (${pending.achievements.size} unlock(s), ${pending.stats.size} stat(s))")
            return
        }
        if (deferBeforeConnect) {
            Log.i(TAG, "Steam achievements: deferring live flush while Steam Cloud sync is running")
            if (!SteamSync.running) resumeDeferred(context)
            return
        }
        try {
            if (active.cancel.asked || !Settings(context).steamAchievements) return
            Log.i(TAG, "Steam achievements: flushing ${pending.achievements.size} unlock(s), ${pending.stats.size} stat(s)")
            SteamConnection(active.cancel).use { steam ->
                steam.logOn(account, state.loginId, renew = false)
                logOutcome(AchievementSync.flushQueue(paths.achievementsQueue, steam, active.cancel))
            }
        } catch (e: SteamRefused) {
            if (!active.cancel.asked) {
                Log.w(TAG, "Steam achievement unlock refused: ${e.result}")
                if (e.again) {
                    val firstForToken = synchronized(lock) {
                        val first = refusedToken != account.token
                        refusedToken = account.token
                        first
                    }
                    if (firstForToken) ScreenLog.add("Steam achievements waiting: sign in to Steam again")
                } else {
                    synchronized(lock) { cooldownUntilMs = SystemClock.elapsedRealtime() + FAILURE_COOLDOWN_MS }
                }
            }
        } catch (e: Exception) {
            if (!active.cancel.asked) {
                synchronized(lock) { cooldownUntilMs = SystemClock.elapsedRealtime() + FAILURE_COOLDOWN_MS }
                Log.w(TAG, "Steam achievement unlock deferred to next sync", e)
            }
        } finally {
            synchronized(lock) {
                if (activeFlush === active) activeFlush = null
            }
            active.finished.countDown()
        }
    }
}
