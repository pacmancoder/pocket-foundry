package app.pocketfoundry.core.steam

import app.pocketfoundry.core.system.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SteamAchievementBridgeTest {
    private fun encodeUnlockBody(id: String): ByteArray {
        val idBytes = id.toByteArray(Charsets.UTF_8)
        return ByteArray(1 + idBytes.size).apply {
            this[0] = SteamAchievementBridge.EVENT_UNLOCK.toByte()
            System.arraycopy(idBytes, 0, this, 1, idBytes.size)
        }
    }

    private fun encodeStatBody(name: String, value: Int): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        return ByteArray(5 + nameBytes.size).apply {
            this[0] = SteamAchievementBridge.EVENT_STAT.toByte()
            this[1] = (value and 0xFF).toByte()
            this[2] = ((value ushr 8) and 0xFF).toByte()
            this[3] = ((value ushr 16) and 0xFF).toByte()
            this[4] = ((value ushr 24) and 0xFF).toByte()
            System.arraycopy(nameBytes, 0, this, 5, nameBytes.size)
        }
    }

    private fun frame(body: ByteArray): ByteArray = ByteArray(2 + body.size).apply {
        this[0] = (body.size and 0xFF).toByte()
        this[1] = ((body.size ushr 8) and 0xFF).toByte()
        System.arraycopy(body, 0, this, 2, body.size)
    }

    private fun rawFrameWithLength(len: Int, body: ByteArray = byteArrayOf()): ByteArray =
        byteArrayOf((len and 0xFF).toByte(), ((len ushr 8) and 0xFF).toByte()) + body

    @Test fun `parseFrame accepts valid unlock and stat frames and rejects malformed ones`() {
        assertEquals(
            SteamAchievementBridge.Event.Unlock("getting-on-track"),
            SteamAchievementBridge.parseFrame(encodeUnlockBody("getting-on-track")),
        )
        assertEquals(
            SteamAchievementBridge.Event.Unlock("ach_1.2-beta"),
            SteamAchievementBridge.parseFrame(encodeUnlockBody("ach_1.2-beta")),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat("circuits", 0),
            SteamAchievementBridge.parseFrame(encodeStatBody("circuits", 0)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat("circuits", -42),
            SteamAchievementBridge.parseFrame(encodeStatBody("circuits", -42)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat("circuits", Int.MAX_VALUE),
            SteamAchievementBridge.parseFrame(encodeStatBody("circuits", Int.MAX_VALUE)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat("circuits", Int.MIN_VALUE),
            SteamAchievementBridge.parseFrame(encodeStatBody("circuits", Int.MIN_VALUE)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Unlock("a".repeat(128)),
            SteamAchievementBridge.parseFrame(encodeUnlockBody("a".repeat(128))),
        )

        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf()))
        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf(SteamAchievementBridge.EVENT_UNLOCK.toByte())))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody("")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody("two words")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody("bad\tid")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody("bad!id")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody("a".repeat(129))))
        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf(9, 'a'.code.toByte())))
        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf(SteamAchievementBridge.EVENT_STAT.toByte(), 0, 0, 0, 0)))
        assertNull(SteamAchievementBridge.parseFrame(encodeStatBody("bad=name", 5)))
    }

    @Test fun `readFrame handles clean EOF, multiple frames, truncation, and invalid lengths`() {
        assertNull(SteamAchievementBridge.readFrame(ByteArrayInputStream(byteArrayOf())))

        val first = encodeUnlockBody("getting-on-track")
        val second = encodeStatBody("circuits", 1234)
        val stream = ByteArrayInputStream(frame(first) + frame(second))
        assertEquals(first.toList(), SteamAchievementBridge.readFrame(stream)?.toList())
        assertEquals(second.toList(), SteamAchievementBridge.readFrame(stream)?.toList())
        assertNull(SteamAchievementBridge.readFrame(stream))

        try {
            SteamAchievementBridge.readFrame(ByteArrayInputStream(byteArrayOf(5)))
            fail("Expected EOFException for truncated header")
        } catch (_: EOFException) {
        }

        try {
            SteamAchievementBridge.readFrame(ByteArrayInputStream(rawFrameWithLength(10, byteArrayOf(1, 2, 3))))
            fail("Expected EOFException for truncated body")
        } catch (_: EOFException) {
        }

        for (badLen in listOf(0, 1, SteamAchievementBridge.MAX_BODY_LEN + 1)) {
            try {
                SteamAchievementBridge.readFrame(ByteArrayInputStream(rawFrameWithLength(badLen)))
                fail("Expected IOException for invalid length $badLen")
            } catch (_: IOException) {
            }
        }
    }

    @Test fun `hasNonVanillaMods recognizes vanilla DLCs, unpacked mods, and default enabled`() {
        val dir = Files.createTempDirectory("pf-mods").toFile()
        try {
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))

            // Directory without info.json does not count as a mod.
            File(dir, "empty-dir").mkdirs()
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))

            // Unpacked mod directory with info.json counts when mod-list.json is absent.
            val unpacked = File(dir, "my-mod").apply { mkdirs() }
            File(unpacked, "info.json").writeText("""{"name":"my-mod"}""")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))
            unpacked.deleteRecursively()

            val someModZip = File(dir, "some-mod_1.0.0.zip").apply { writeBytes(byteArrayOf(1)) }
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            val modList = File(dir, "mod-list.json")
            modList.writeText(
                """{"mods":[
                    {"name":"base","enabled":true},
                    {"name":"core","enabled":true},
                    {"name":"elevated-rails","enabled":true},
                    {"name":"quality","enabled":true},
                    {"name":"recycler","enabled":true},
                    {"name":"space-age","enabled":true},
                    {"name":"some-mod","enabled":false}
                ]}"""
            )
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))

            // Omitted "enabled" defaults to true.
            modList.writeText("""{"mods":[{"name":"base"},{"name":"some-mod"}]}""")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            modList.writeText(
                """{"mods":[
                    {"name":"base","enabled":true},
                    {"name":"some-mod","enabled":true}
                ]}"""
            )
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            // Remove the mod zip before testing vanilla-only mod-list.json entries.
            someModZip.delete()

            // Leading UTF-8 BOM in vanilla mod-list.json is accepted.
            modList.writeText("\uFEFF" + """{"mods":[{"name":"base","enabled":true}]}""")
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))

            // Empty mods list is vanilla; malformed/empty/missing-"mods"/non-object entries fail closed.
            modList.writeText("""{"mods":[]}""")
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))

            modList.writeText("""{}""")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            modList.writeText("")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            modList.writeText("""{"mods":["not-an-object"]}""")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            modList.writeText("not-json")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))

            // Disabled mod zip listed in mod-list.json is still vanilla; unlisted mod zip is modded.
            modList.writeText("""{"mods":[{"name":"base","enabled":true},{"name":"some-mod","enabled":false}]}""")
            val disabledZip = File(dir, "some-mod_1.2.3.zip").apply { writeBytes(byteArrayOf(1)) }
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))
            val unlistedZip = File(dir, "unlisted-mod_0.1.0.zip").apply { writeBytes(byteArrayOf(1)) }
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))
            unlistedZip.delete()
            disabledZip.delete()

            // Corrupt mod-list.json directory fails closed.
            modList.delete()
            assertTrue(modList.mkdir())
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `environment enables preload only when toggle is on and library exists`() {
        val root = Files.createTempDirectory("pf-steam-env").toFile()
        try {
            val paths = Paths(File(root, "files"), File(root, "lib"))
            assertEquals(emptyMap<String, String>(), SteamAchievementBridge.environment(paths, enabled = false))
            assertEquals(emptyMap<String, String>(), SteamAchievementBridge.environment(paths, enabled = true))

            paths.steamAchievements.parentFile!!.mkdirs()
            paths.steamAchievements.writeBytes(byteArrayOf(1))
            assertEquals(emptyMap<String, String>(), SteamAchievementBridge.environment(paths, enabled = false))
            assertEquals(
                mapOf(
                    "LD_PRELOAD" to paths.steamAchievements.path,
                    SteamAchievementBridge.SOCKET_ENV to paths.steamSocket.path,
                ),
                SteamAchievementBridge.environment(paths, enabled = true),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `onFrame re-reads mod-list on every event to reflect mid-session mod syncs`() {
        val root = Files.createTempDirectory("pf-steam-frame").toFile()
        try {
            val paths = Paths(File(root, "files"), File(root, "lib"))
            var flushes = 0
            val logs = ArrayList<String>()

            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody("getting-on-track"),
                    paths,
                    enabled = false,
                    logs::add,
                ) { flushes++ }
            )
            assertTrue(AchievementQueue.read(paths.achievementsQueue).isEmpty)
            assertEquals(0, flushes)

            // Vanilla startup (no mods directory yet).
            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody("getting-on-track"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            // Duplicate unlock already in queue does not log or re-schedule a flush.
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody("getting-on-track"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeStatBody("circuits", 500),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            // Identical stat value does not re-queue or trigger another flush.
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeStatBody("circuits", 500),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertEquals(2, flushes)

            // Mid-session mod sync enables a non-vanilla mod: subsequent unlocks and stats must be skipped immediately.
            paths.mods.mkdirs()
            val modList = File(paths.mods, "mod-list.json")
            modList.writeText("""{"mods":[{"name":"base","enabled":true},{"name":"bob","enabled":true}]}""")
            val logsBeforeModded = logs.size
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody("modded-test"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertEquals(logsBeforeModded + 1, logs.size)
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeStatBody("circuits", 999),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            // Modded stat skips do not spam screen log.
            assertEquals(logsBeforeModded + 1, logs.size)
            assertEquals(2, flushes)

            // Switching back to vanilla via mod sync re-enables unlocking on the very next event.
            modList.writeText("""{"mods":[{"name":"base","enabled":true},{"name":"bob","enabled":false}]}""")
            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody("steam-all-the-way"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            val pending = AchievementQueue.read(paths.achievementsQueue)
            assertEquals(listOf("getting-on-track", "steam-all-the-way"), pending.achievements)
            assertEquals(mapOf("circuits" to 500), pending.stats)
            assertEquals(3, flushes)
            assertEquals(
                listOf(
                    "Steam achievements: queued getting-on-track",
                    "Steam achievements: skipped modded achievement modded-test",
                    "Steam achievements: queued steam-all-the-way",
                ),
                logs,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `scheduleWith tracks generations and cancelPending clears scheduled work`() {
        try {
            val firstRan = AtomicInteger(0)
            val secondRan = CountDownLatch(1)
            val gen1 = SteamAchievementBridge.scheduleWith({ firstRan.incrementAndGet() }, delayMs = 200)
            assertTrue(SteamAchievementBridge.pendingScheduled())

            val gen2 = SteamAchievementBridge.scheduleWith({ secondRan.countDown() }, delayMs = 30)
            assertTrue(gen2 > gen1)
            assertTrue(SteamAchievementBridge.pendingScheduled())
            assertTrue(secondRan.await(2, TimeUnit.SECONDS))
            assertEquals(0, firstRan.get())
            assertFalse(SteamAchievementBridge.pendingScheduled())

            // Deterministic test: block the executor thread, queue a stale task, cancelPending() while queued,
            // then unblock the executor and verify the stale task never runs.
            val blockerEntered = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val staleRan = AtomicInteger(0)
            val sentinelRan = CountDownLatch(1)
            SteamAchievementBridge.scheduleWith({
                blockerEntered.countDown()
                releaseBlocker.await(2, TimeUnit.SECONDS)
            }, delayMs = 0)
            assertTrue(blockerEntered.await(2, TimeUnit.SECONDS))

            SteamAchievementBridge.scheduleWith({ staleRan.incrementAndGet() }, delayMs = 0)
            assertTrue(SteamAchievementBridge.pendingScheduled())
            Thread.sleep(30) // Allow the stale task to reach the executor queue behind the blocker.
            SteamAchievementBridge.cancelPending()
            assertFalse(SteamAchievementBridge.pendingScheduled())
            releaseBlocker.countDown()

            // Schedule a later sentinel task on the same single-thread executor to flush the queue deterministically.
            SteamAchievementBridge.scheduleWith({ sentinelRan.countDown() }, delayMs = 0)
            assertTrue(sentinelRan.await(2, TimeUnit.SECONDS))
            assertEquals(0, staleRan.get())
        } finally {
            SteamAchievementBridge.cancelPending()
        }
    }
}
