package app.pocketfoundry.core.steam

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import app.pocketfoundry.core.game.Session
import app.pocketfoundry.core.saves.Saves
import app.pocketfoundry.core.system.Cancel
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings
import app.pocketfoundry.core.system.TAG
import app.pocketfoundry.core.system.background
import app.pocketfoundry.core.system.mainHandler
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

object SteamSync {
    sealed interface Status {
        data object SignedOut : Status
        data object SignInAgain : Status
        data object NotChecked : Status
        class Working(val text: String, val done: Float?) : Status
        class Synced(val result: CloudSync.Result) : Status
        class Choose(val result: CloudSync.Result) : Status
        class Heavy(val bytes: Long) : Status
        data object Offline : Status
        class Failed(val message: String) : Status
    }

    private class Trip {
        val cancel = Cancel()
        val cancelling = AtomicBoolean()
        val finished = CountDownLatch(1)
        @Volatile var connection: SteamConnection? = null

        fun stop() {
            cancelling.set(true)
            connection?.close()
            cancel.ask()
        }
    }

    @Volatile private var trip: Trip? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val waitingForNetwork = AtomicBoolean()
    private val loading = AtomicBoolean()
    private var checkedAt: Long? = null
    private var checkedSaves: List<String>? = null

    var status: Status = Status.NotChecked
        private set(value) {
            field = value
            listeners.forEach { it() }
        }

    val running get() = trip != null
    val cancelling get() = trip?.cancelling?.get() == true

    fun addListener(listener: () -> Unit) = listeners.add(listener)
    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    fun keepSynced(context: Context) {
        val state = SteamState.loaded ?: return load(context)
        if (state.account == null) {
            if (status != Status.SignedOut && status != Status.SignInAgain && trip == null) status = Status.SignedOut
            return
        }
        if (trip != null || Session.inGame) return
        val since = checkedAt?.let { SystemClock.elapsedRealtime() - it }
        val unfinished = status == Status.Offline || status is Status.Failed
        if (due(since, unfinished) { savesNow(context) != checkedSaves }) sync(context)
    }

    private fun load(context: Context) {
        if (!loading.compareAndSet(false, true)) return
        val app = context.applicationContext
        background("steam-state", { SteamState.of(app) }) { listeners.forEach { it() } }
    }

    internal fun due(sinceMs: Long?, unfinished: Boolean, savesChanged: () -> Boolean) = when {
        sinceMs == null -> true
        unfinished -> sinceMs >= RETRY_MS
        else -> sinceMs >= CHECK_MS || savesChanged()
    }

    fun sync(context: Context, picks: Map<String, CloudSync.Pick> = emptyMap(), anySize: Boolean = false) {
        val app = context.applicationContext
        val state = SteamState.of(app)
        val account = state.account ?: return
        if (trip != null || Session.inGame) return
        val now = Trip().also { trip = it }
        val limit = if (anySize || !metered(app)) null else MOBILE_DATA_BYTES
        status = Status.Working("Connecting to Steam", null)
        SteamService.cancelDoneNotification(app)
        SteamService.keepAlive(context)
        var told: Pair<String, Int?>? = null
        background("steam-sync", {
            try {
                SteamAchievementBridge.stopWithin(STOPPING_MS)
                SteamConnection(now.cancel).also { now.connection = it }.use { steam ->
                    state.account = steam.logOn(account, state.loginId)
                    state.save()
                    val paths = Paths(app)
                    val queue = paths.achievementsQueue.takeIf { Settings(app).steamAchievements }
                    CloudSync(
                        steam = steam,
                        state = state,
                        saves = paths.saves,
                        cancel = now.cancel,
                        gameData = paths.gameData,
                        achievementsQueue = queue,
                    ).run(picks, limit) { text, done ->
                        val percent = done?.let { (it * 100).toInt() }
                        if (text to percent != told) {
                            told = text to percent
                            mainHandler.post { if (trip === now && !now.cancelling.get()) status = Status.Working(text, done) }
                        }
                    }.also {
                        state.lastSync = System.currentTimeMillis()
                        state.save()
                    }
                }
            } finally {
                now.finished.countDown()
            }
        }) { result ->
            trip = null
            checkedAt = SystemClock.elapsedRealtime()
            checkedSaves = savesNow(app)
            val cancelled = now.cancel.asked || now.cancelling.get()
            result.exceptionOrNull()?.takeUnless { cancelled }?.let { Log.w(TAG, "Steam Cloud sync", it) }
            val ended = if (cancelled) Status.NotChecked else result.fold(::ended, ::ended)
            val wasSignedIn = state.account != null
            if (ended == Status.SignInAgain && wasSignedIn) {
                state.account = null
                state.save()
            }
            if (wasSignedIn && ended == Status.Offline) tellWhenOnline(app)
            val nextStatus = if (!wasSignedIn) Status.SignedOut else ended
            status = nextStatus
            if (!cancelled && wasSignedIn && !SteamService.appVisible) {
                SteamService.notifyFinished(app, nextStatus)
            }
            if (!cancelled && state.account != null && ended != Status.SignInAgain && ended != Status.Offline) {
                SteamAchievementBridge.resumeDeferred(app)
            }
        }
    }

    /** Cancels an active sync without blocking the caller (safe from the main thread). */
    fun cancel() {
        val now = trip ?: return
        if (now.cancelling.compareAndSet(false, true)) {
            status = Status.Working("Cancelling…", null)
            thread(name = "pocketfoundry-steam-cancel", isDaemon = true) { now.stop() }
        }
    }

    fun signedIn(context: Context) {
        checkedAt = null
        status = Status.NotChecked
        sync(context)
    }

    fun signedOut(context: Context? = null) {
        SteamAchievementBridge.cancelPending()
        context?.let(SteamService::cancelDoneNotification)
        checkedAt = null
        status = Status.SignedOut
    }

    fun finishWithin(ms: Long) {
        val now = trip ?: return
        if (now.finished.await(ms, TimeUnit.MILLISECONDS)) return
        now.stop()
        now.finished.await(STOPPING_MS, TimeUnit.MILLISECONDS)
    }

    internal fun ended(result: CloudSync.Result): Status =
        if (result.later.any { !it.save.autosave }) Status.Choose(result) else Status.Synced(result)

    internal fun ended(error: Throwable): Status = when {
        error is SteamRefused && error.again -> Status.SignInAgain
        error is CloudSync.TooHeavy -> Status.Heavy(error.bytes)
        error is SteamOffline || error is SocketException || error is SocketTimeoutException ||
            error is UnknownHostException || error is SSLException -> Status.Offline
        else -> Status.Failed((error as? IOException)?.message ?: "The sync stopped on an error. See Logs.")
    }

    private fun savesNow(context: Context): List<String> =
        watchedFiles(Paths(context), Settings(context).steamAchievements)

    internal fun watchedFiles(paths: Paths, syncAchievements: Boolean): List<String> {
        val files = buildList {
            addAll(Saves.all(paths))
            CloudBlueprints.localFile(paths.gameData)?.let(::add)
            if (syncAchievements) {
                addAll(CloudAchievements.localFiles(paths.gameData))
                paths.achievementsQueue.takeIf { it.isFile && it.length() > 0L }?.let(::add)
            }
        }.map { "${it.name}:${it.length()}:${it.lastModified()}" }
        return if (syncAchievements) files + "steam-achievements:on" else files
    }

    private fun metered(context: Context) = context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    private fun tellWhenOnline(context: Context) {
        if (!waitingForNetwork.compareAndSet(false, true)) return
        val networks = context.getSystemService(ConnectivityManager::class.java)
        networks.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networks.unregisterNetworkCallback(this)
                waitingForNetwork.set(false)
                mainHandler.postDelayed({
                    checkedAt = null
                    listeners.forEach { it() }
                }, SETTLING_MS)
            }
        })
    }

    private const val CHECK_MS = 5 * 60_000L
    private const val RETRY_MS = 30_000L
    private const val SETTLING_MS = 2_000L
    private const val STOPPING_MS = 5_000L
    private const val MOBILE_DATA_BYTES = 20_000_000L
}
