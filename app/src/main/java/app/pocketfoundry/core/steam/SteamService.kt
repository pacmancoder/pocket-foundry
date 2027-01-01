package app.pocketfoundry.core.steam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import app.pocketfoundry.LauncherActivity
import app.pocketfoundry.R
import app.pocketfoundry.core.game.Session
import app.pocketfoundry.core.system.TAG
import app.pocketfoundry.core.system.mainHandler
import app.pocketfoundry.ui.screens.saves.achievementUnlockedWords
import app.pocketfoundry.ui.screens.saves.cloudLook
import app.pocketfoundry.ui.screens.saves.movedWords
import kotlin.math.roundToInt

/**
 * Single service coordinating Steam Cloud sync, live achievement unlocks, and Steam playing status.
 *
 * Promotes itself to a `dataSync` foreground service only while background Steam network work runs
 * outside a game session (Cloud sync, or a brief trailing achievement flush after quitting); while
 * Factorio is running, [app.pocketfoundry.core.game.GameService] already keeps the process alive,
 * avoiding a duplicate persistent notification and preserving Android's `dataSync` FGS quota.
 */
class SteamService : Service() {
    internal data class NotificationState(
        val text: String,
        val percent: Int?,
        val indeterminate: Boolean,
        val cancellable: Boolean,
    ) {
        fun samePhase(other: NotificationState): Boolean =
            text == other.text && indeterminate == other.indeterminate && cancellable == other.cancellable
    }

    internal enum class NotifyDecision { NOW, DELAY, SKIP }

    private val update: () -> Unit = { if (!destroyed) refresh(force = false) }
    private val postUpdate = Runnable { if (!destroyed) refresh(force = false) }
    private val updateFromAnyThread: () -> Unit = { mainHandler.post(postUpdate) }
    private val delayedNotify = Runnable { if (!destroyed) refresh(force = true) }
    private var destroyed = false
    private var lastNotifyMs = 0L
    private var lastState: NotificationState? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        SteamSync.addListener(update)
        SteamAchievementBridge.addBusyListener(updateFromAnyThread)
        Session.addListener(update)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) SteamSync.cancel()
        val current = currentState()
        ServiceCompat.startForeground(this, ID, progressNotification(current),
                                      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        lastState = current
        lastNotifyMs = SystemClock.elapsedRealtime()
        refresh(force = false)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(delayedNotify)
        mainHandler.removeCallbacks(postUpdate)
        Session.removeListener(update)
        SteamAchievementBridge.removeBusyListener(updateFromAnyThread)
        SteamSync.removeListener(update)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refresh(force: Boolean) {
        if (!needsForeground(SteamSync.running, SteamAchievementBridge.busy, Session.inGame)) {
            mainHandler.removeCallbacks(delayedNotify)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val next = currentState()
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastNotifyMs
        when (notifyDecision(lastState, next, elapsed, force)) {
            NotifyDecision.NOW -> {
                mainHandler.removeCallbacks(delayedNotify)
                lastState = next
                lastNotifyMs = now
                getSystemService(NotificationManager::class.java).notify(ID, progressNotification(next))
            }
            NotifyDecision.DELAY -> {
                mainHandler.removeCallbacks(delayedNotify)
                mainHandler.postDelayed(delayedNotify, (NOTIFY_INTERVAL_MS - elapsed).coerceAtLeast(1L))
            }
            NotifyDecision.SKIP -> {}
        }
    }

    private fun currentState(): NotificationState = notificationState(
        syncRunning = SteamSync.running,
        syncStatus = SteamSync.status,
        syncCancelling = SteamSync.cancelling,
        achievementsBusy = SteamAchievementBridge.busy,
        connectingText = getString(R.string.steam_sync_connecting),
        unlockingText = getString(R.string.steam_sync_unlocking),
    )

    private fun progressNotification(state: NotificationState): Notification {
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.steam_sync_title))
            .setContentText(state.text)
            .setContentIntent(openPendingIntent(this))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (state.indeterminate) builder.setProgress(0, 0, true)
        else if (state.percent != null) builder.setProgress(100, state.percent, false)
        if (state.cancellable) {
            val cancel = PendingIntent.getService(
                this, 2, Intent(this, SteamService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.steam_sync_cancel), cancel).build())
        }
        return builder.build()
    }

    companion object {
        const val EXTRA_OPEN_STEAM_CLOUD = "dev.pocketfoundry.OPEN_STEAM_CLOUD"
        private const val CHANNEL = "steam"
        private const val ID = 2
        private const val DONE_ID = 3
        private const val ACTION_CANCEL = "dev.pocketfoundry.CANCEL_STEAM_SYNC"
        internal const val NOTIFY_INTERVAL_MS = 300L

        /** True while [LauncherActivity] is resumed so background completion notifications stay quiet in-app. */
        @Volatile var appVisible = false
            private set

        fun onAppResumed(context: Context) {
            appVisible = true
            cancelDoneNotification(context)
            keepAlive(context)
        }

        fun onAppPaused() {
            appVisible = false
        }

        /** Called before Factorio launches: stops any active Cloud sync and starts the achievement socket bridge. */
        fun onGameStarting(context: Context) {
            SteamSync.finishWithin(0)
            SteamAchievementBridge.start(context.applicationContext)
        }

        /** Called once Factorio is running: starts Steam playing presence when not running an internal test tool. */
        fun onGameStarted(context: Context, testing: Boolean) {
            if (!testing) SteamPresence.start(context)
        }

        fun onGamePaused() = SteamPresence.pause()

        fun onGameResumed() = SteamPresence.resume()

        fun onGameQuitting() = SteamPresence.stop()

        /**
         * Called when Factorio exits (after [Session.inGame] becomes false): stops presence and, if a trailing
         * achievement unlock is still flushing, promotes [SteamService] before [app.pocketfoundry.core.game.GameService] stops.
         */
        fun onGameStopped(context: Context) {
            SteamPresence.stop()
            if (SteamAchievementBridge.busy) keepAlive(context)
        }

        fun onPresenceSettingChanged(context: Context, enabled: Boolean) =
            SteamPresence.onSettingChanged(context, enabled)

        fun onAchievementsSettingChanged(enabled: Boolean) {
            if (!enabled) SteamAchievementBridge.cancelPending()
        }

        /** Stops all Steam background activity (sync, live achievement flush, and presence) before sign-out. */
        fun stopAll(timeoutMs: Long) {
            SteamSync.finishWithin(0)
            SteamAchievementBridge.stopWithin(timeoutMs)
            SteamPresence.stop()
        }

        fun keepAlive(context: Context) {
            if (!needsForeground(SteamSync.running, SteamAchievementBridge.busy, Session.inGame)) return
            try {
                context.startForegroundService(Intent(context, SteamService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12+ refuses starting a foreground service from the background.
                Log.w(TAG, "Steam Cloud's notification waits for the app to be seen", e)
            }
        }

        fun notifyFinished(context: Context, status: SteamSync.Status) {
            val text = doneNotificationText(status) ?: return
            ensureChannel(context)
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.steam_sync_title))
                .setContentText(text)
                .setContentIntent(openPendingIntent(context))
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(DONE_ID, notification)
        }

        fun cancelDoneNotification(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(DONE_ID)
        }

        internal fun needsForeground(syncRunning: Boolean, achievementsBusy: Boolean, inGame: Boolean): Boolean =
            !inGame && (syncRunning || achievementsBusy)

        internal fun notificationState(
            syncRunning: Boolean,
            syncStatus: SteamSync.Status,
            syncCancelling: Boolean,
            achievementsBusy: Boolean,
            connectingText: String,
            unlockingText: String,
        ): NotificationState {
            if (syncRunning) {
                val working = syncStatus as? SteamSync.Status.Working
                val text = working?.text ?: connectingText
                val percent = if (syncCancelling) null else working?.done?.coerceIn(0f, 1f)?.let { (it * 100).roundToInt() }
                return NotificationState(
                    text = text,
                    percent = percent,
                    indeterminate = percent == null,
                    cancellable = !syncCancelling,
                )
            }
            if (achievementsBusy) {
                return NotificationState(
                    text = unlockingText,
                    percent = null,
                    indeterminate = true,
                    cancellable = false,
                )
            }
            return NotificationState(
                text = connectingText,
                percent = null,
                indeterminate = true,
                cancellable = false,
            )
        }

        internal fun notifyDecision(
            previous: NotificationState?,
            next: NotificationState,
            elapsedSinceLastMs: Long,
            force: Boolean,
        ): NotifyDecision {
            if (force || previous == null || !previous.samePhase(next)) return NotifyDecision.NOW
            if (previous.percent == next.percent) return NotifyDecision.SKIP
            return if (elapsedSinceLastMs >= NOTIFY_INTERVAL_MS) NotifyDecision.NOW else NotifyDecision.DELAY
        }

        internal fun doneNotificationText(status: SteamSync.Status): String? = when (status) {
            is SteamSync.Status.Synced -> listOfNotNull(
                movedWords(status.result),
                achievementUnlockedWords(status.result),
                status.result.achievementWarning,
            ).takeIf { it.isNotEmpty() }?.joinToString(" ")
            is SteamSync.Status.Choose -> cloudLook(status).words
            is SteamSync.Status.Heavy -> "${status.bytes / 1_000_000} MB is waiting for Wi-Fi."
            SteamSync.Status.SignInAgain -> "Steam signed this phone out. Sign in again."
            SteamSync.Status.Offline -> "No connection to Steam."
            is SteamSync.Status.Failed -> status.message
            else -> null
        }

        private fun ensureChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.steam_notification_channel),
                                    NotificationManager.IMPORTANCE_LOW))
        }

        private fun openPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, LauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_OPEN_STEAM_CLOUD, true)
            }
            return PendingIntent.getActivity(context, 3, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }
}
