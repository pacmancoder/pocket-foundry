package app.pocketfoundry.core.steam

import app.pocketfoundry.core.steam.SteamService.NotificationState
import app.pocketfoundry.core.steam.SteamService.NotifyDecision
import app.pocketfoundry.core.steam.SteamSync.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SteamServiceTest {
    private fun clash(name: String) = CloudSync.Conflict(CloudSave("$name.zip", "p/$name.zip", "aa", 1, 2), File("$name.zip"))

    @Test fun `foreground service runs only for background Steam work outside an active game`() {
        assertFalse(SteamService.needsForeground(syncRunning = false, achievementsBusy = false, inGame = false))
        assertTrue(SteamService.needsForeground(syncRunning = true, achievementsBusy = false, inGame = false))
        assertTrue(SteamService.needsForeground(syncRunning = false, achievementsBusy = true, inGame = false))
        assertTrue(SteamService.needsForeground(syncRunning = true, achievementsBusy = true, inGame = false))

        // While playing, GameService already keeps the process alive in the foreground.
        assertFalse(SteamService.needsForeground(syncRunning = false, achievementsBusy = false, inGame = true))
        assertFalse(SteamService.needsForeground(syncRunning = true, achievementsBusy = false, inGame = true))
        assertFalse(SteamService.needsForeground(syncRunning = false, achievementsBusy = true, inGame = true))
        assertFalse(SteamService.needsForeground(syncRunning = true, achievementsBusy = true, inGame = true))
    }

    @Test fun `notification state reflects sync progress, cancelling, and post-game achievement flush`() {
        val connecting = SteamService.notificationState(
            syncRunning = true,
            syncStatus = Status.Working("Connecting to Steam", null),
            syncCancelling = false,
            achievementsBusy = false,
            connectingText = "Connecting to Steam",
            unlockingText = "Unlocking achievements",
        )
        assertEquals(NotificationState("Connecting to Steam", null, indeterminate = true, cancellable = true), connecting)

        val downloading = SteamService.notificationState(
            syncRunning = true,
            syncStatus = Status.Working("Downloading base", 0.426f),
            syncCancelling = false,
            achievementsBusy = false,
            connectingText = "Connecting to Steam",
            unlockingText = "Unlocking achievements",
        )
        assertEquals(NotificationState("Downloading base", 43, indeterminate = false, cancellable = true), downloading)

        val cancelling = SteamService.notificationState(
            syncRunning = true,
            syncStatus = Status.Working("Cancelling…", null),
            syncCancelling = true,
            achievementsBusy = false,
            connectingText = "Connecting to Steam",
            unlockingText = "Unlocking achievements",
        )
        assertEquals(NotificationState("Cancelling…", null, indeterminate = true, cancellable = false), cancelling)

        val unlocking = SteamService.notificationState(
            syncRunning = false,
            syncStatus = Status.NotChecked,
            syncCancelling = false,
            achievementsBusy = true,
            connectingText = "Connecting to Steam",
            unlockingText = "Unlocking achievements",
        )
        assertEquals(NotificationState("Unlocking achievements", null, indeterminate = true, cancellable = false), unlocking)
    }

    @Test fun `notification throttle posts phase changes immediately and rate-limits same-phase percentages`() {
        val p10 = NotificationState("Downloading base", 10, indeterminate = false, cancellable = true)
        val p11 = NotificationState("Downloading base", 11, indeterminate = false, cancellable = true)
        val otherFile = NotificationState("Uploading base", 11, indeterminate = false, cancellable = true)

        assertEquals(NotifyDecision.NOW, SteamService.notifyDecision(null, p10, 0L, force = false))
        assertEquals(NotifyDecision.SKIP, SteamService.notifyDecision(p10, p10, 0L, force = false))
        assertEquals(NotifyDecision.DELAY, SteamService.notifyDecision(p10, p11, 50L, force = false))
        assertEquals(NotifyDecision.NOW, SteamService.notifyDecision(p10, p11, SteamService.NOTIFY_INTERVAL_MS, force = false))
        assertEquals(NotifyDecision.NOW, SteamService.notifyDecision(p10, p11, 50L, force = true))
        assertEquals(NotifyDecision.NOW, SteamService.notifyDecision(p11, otherFile, 10L, force = false))
    }

    @Test fun `background completion notification stays silent on no-op sync and reports transfers or issues`() {
        assertNull(SteamService.doneNotificationText(Status.Working("Checking", null)))
        assertNull(SteamService.doneNotificationText(Status.NotChecked))
        assertNull(SteamService.doneNotificationText(Status.SignedOut))
        assertNull(SteamService.doneNotificationText(Status.Synced(CloudSync.Result(emptyList(), emptyList(), emptyList()))))

        assertEquals(
            "Got base from Steam.",
            SteamService.doneNotificationText(Status.Synced(CloudSync.Result(listOf("base"), emptyList(), emptyList()))),
        )
        assertEquals(
            "Unlocked 1 achievement on Steam.",
            SteamService.doneNotificationText(
                Status.Synced(CloudSync.Result(emptyList(), emptyList(), emptyList(), achievementsUnlocked = listOf("getting-on-track")))
            ),
        )
        assertEquals(
            "Choose a save",
            SteamService.doneNotificationText(Status.Choose(CloudSync.Result(emptyList(), emptyList(), listOf(clash("base"))))),
        )
        assertEquals(
            "31 MB is waiting for Wi-Fi.",
            SteamService.doneNotificationText(Status.Heavy(31_000_000L)),
        )
        assertEquals(
            "Steam signed this phone out. Sign in again.",
            SteamService.doneNotificationText(Status.SignInAgain),
        )
        assertEquals(
            "No connection to Steam.",
            SteamService.doneNotificationText(Status.Offline),
        )
        assertEquals(
            "Steam Cloud said Busy",
            SteamService.doneNotificationText(Status.Failed("Steam Cloud said Busy")),
        )
    }

    @Test fun `SteamAchievementBridge busy state notifies listeners across schedule, run, and cancel`() {
        val calls = AtomicInteger(0)
        val done = CountDownLatch(1)
        val listener: () -> Unit = {
            calls.incrementAndGet()
            if (!SteamAchievementBridge.busy) done.countDown()
        }
        SteamAchievementBridge.cancelPending()
        assertFalse(SteamAchievementBridge.busy)
        SteamAchievementBridge.addBusyListener(listener)
        try {
            SteamAchievementBridge.scheduleWith({ _ -> }, delayMs = 20L)
            assertTrue(SteamAchievementBridge.busy)
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(SteamAchievementBridge.busy)
            assertTrue(calls.get() >= 2)

            SteamAchievementBridge.scheduleWith({ _ -> }, delayMs = 60_000L)
            assertTrue(SteamAchievementBridge.busy)
            SteamAchievementBridge.cancelPending()
            assertFalse(SteamAchievementBridge.busy)
        } finally {
            SteamAchievementBridge.removeBusyListener(listener)
            SteamAchievementBridge.cancelPending()
        }
    }
}
