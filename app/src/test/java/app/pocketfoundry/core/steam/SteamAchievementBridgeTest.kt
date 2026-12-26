package app.pocketfoundry.core.steam

import app.pocketfoundry.core.runtime.ProcessEnvironment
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
    private fun encodeUnlockBody(mode: Int, id: String): ByteArray {
        val idBytes = id.toByteArray(Charsets.UTF_8)
        return ByteArray(2 + idBytes.size).apply {
            this[0] = SteamAchievementBridge.EVENT_UNLOCK.toByte()
            this[1] = mode.toByte()
            System.arraycopy(idBytes, 0, this, 2, idBytes.size)
        }
    }

    private fun encodeStatBody(mode: Int, name: String, value: Int): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        return ByteArray(6 + nameBytes.size).apply {
            this[0] = SteamAchievementBridge.EVENT_STAT.toByte()
            this[1] = mode.toByte()
            this[2] = (value and 0xFF).toByte()
            this[3] = ((value ushr 8) and 0xFF).toByte()
            this[4] = ((value ushr 16) and 0xFF).toByte()
            this[5] = ((value ushr 24) and 0xFF).toByte()
            System.arraycopy(nameBytes, 0, this, 6, nameBytes.size)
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
            SteamAchievementBridge.Event.Unlock(SteamAchievementBridge.ModMode.VANILLA, "getting-on-track"),
            SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "getting-on-track")),
        )
        assertEquals(
            SteamAchievementBridge.Event.Unlock(SteamAchievementBridge.ModMode.MODDED, "lazy-bastard"),
            SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_MODDED, "lazy-bastard")),
        )
        assertEquals(
            SteamAchievementBridge.Event.Unlock(SteamAchievementBridge.ModMode.UNKNOWN, "ach_1.2-beta"),
            SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_UNKNOWN, "ach_1.2-beta")),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat(SteamAchievementBridge.ModMode.VANILLA, "circuits", 0),
            SteamAchievementBridge.parseFrame(encodeStatBody(SteamAchievementBridge.MODE_VANILLA, "circuits", 0)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat(SteamAchievementBridge.ModMode.UNKNOWN, "circuits", -42),
            SteamAchievementBridge.parseFrame(encodeStatBody(SteamAchievementBridge.MODE_UNKNOWN, "circuits", -42)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat(SteamAchievementBridge.ModMode.MODDED, "circuits", Int.MAX_VALUE),
            SteamAchievementBridge.parseFrame(encodeStatBody(SteamAchievementBridge.MODE_MODDED, "circuits", Int.MAX_VALUE)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Stat(SteamAchievementBridge.ModMode.VANILLA, "circuits", Int.MIN_VALUE),
            SteamAchievementBridge.parseFrame(encodeStatBody(SteamAchievementBridge.MODE_VANILLA, "circuits", Int.MIN_VALUE)),
        )
        assertEquals(
            SteamAchievementBridge.Event.Unlock(SteamAchievementBridge.ModMode.VANILLA, "a".repeat(128)),
            SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "a".repeat(128))),
        )

        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf()))
        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf(1, 1)))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody(9, "getting-on-track")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "two words")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "bad\tid")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "bad!id")))
        assertNull(SteamAchievementBridge.parseFrame(encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "a".repeat(129))))
        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf(9, 1, 'a'.code.toByte())))
        assertNull(SteamAchievementBridge.parseFrame(byteArrayOf(SteamAchievementBridge.EVENT_STAT.toByte(), 1, 0, 0, 0, 0)))
        assertNull(SteamAchievementBridge.parseFrame(encodeStatBody(SteamAchievementBridge.MODE_VANILLA, "bad=name", 5)))
    }

    @Test fun `readFrame handles clean EOF, multiple frames, truncation, and invalid lengths`() {
        assertNull(SteamAchievementBridge.readFrame(ByteArrayInputStream(byteArrayOf())))

        val first = encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "getting-on-track")
        val second = encodeStatBody(SteamAchievementBridge.MODE_VANILLA, "circuits", 1234)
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

        for (badLen in listOf(0, 1, 2, SteamAchievementBridge.MAX_BODY_LEN + 1)) {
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

            File(dir, "some-mod_1.0.0.zip").writeBytes(byteArrayOf(1))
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

            modList.writeText("not-json")
            assertTrue(SteamAchievementBridge.hasNonVanillaMods(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `processEnvironment and environment enable preload only when toggle is on and library exists`() {
        val root = Files.createTempDirectory("pf-steam-env").toFile()
        try {
            val paths = Paths(File(root, "files"), File(root, "lib"))
            assertEquals(ProcessEnvironment.EMPTY, SteamAchievementBridge.processEnvironment(paths, enabled = false))
            assertEquals(ProcessEnvironment.EMPTY, SteamAchievementBridge.processEnvironment(paths, enabled = true))
            assertTrue(SteamAchievementBridge.environment(paths, enabled = true).isEmpty())

            paths.steamAchievements.parentFile!!.mkdirs()
            paths.steamAchievements.writeBytes(byteArrayOf(1))
            assertEquals(ProcessEnvironment.EMPTY, SteamAchievementBridge.processEnvironment(paths, enabled = false))
            assertEquals(
                ProcessEnvironment(
                    variables = mapOf(SteamAchievementBridge.SOCKET_ENV to paths.steamSocket.path),
                    preloads = listOf(paths.steamAchievements.path),
                ),
                SteamAchievementBridge.processEnvironment(paths, enabled = true),
            )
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

    @Test fun `onFrame skips disabled or modded events and queues vanilla achievements and stats`() {
        val root = Files.createTempDirectory("pf-steam-frame").toFile()
        try {
            val paths = Paths(File(root, "files"), File(root, "lib"))
            var flushes = 0
            val logs = ArrayList<String>()

            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "getting-on-track"),
                    paths,
                    enabled = false,
                    logs::add,
                ) { flushes++ }
            )
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody(SteamAchievementBridge.MODE_MODDED, "lazy-bastard"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertEquals(1, logs.size)
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeStatBody(SteamAchievementBridge.MODE_MODDED, "circuits", 10),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            // Modded stat skips do not spam screen log.
            assertEquals(1, logs.size)
            assertTrue(AchievementQueue.read(paths.achievementsQueue).isEmpty)
            assertEquals(0, flushes)

            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "getting-on-track"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody(SteamAchievementBridge.MODE_UNKNOWN, "steam-all-the-way"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeStatBody(SteamAchievementBridge.MODE_VANILLA, "circuits", 500),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            // Identical stat value does not re-queue or trigger another flush.
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeStatBody(SteamAchievementBridge.MODE_VANILLA, "circuits", 500),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            val pending = AchievementQueue.read(paths.achievementsQueue)
            assertEquals(listOf("getting-on-track", "steam-all-the-way"), pending.achievements)
            assertEquals(mapOf("circuits" to 500), pending.stats)
            assertEquals(3, flushes)

            paths.mods.mkdirs()
            File(paths.mods, "mod-list.json").writeText("""{"mods":[{"name":"base","enabled":true},{"name":"bob","enabled":true}]}""")
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody(SteamAchievementBridge.MODE_UNKNOWN, "modded-test"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            assertFalse(
                SteamAchievementBridge.onFrame(
                    encodeStatBody(SteamAchievementBridge.MODE_UNKNOWN, "circuits", 999),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            // Ground-truth MODE_VANILLA is still accepted even if mod-list.json lists a non-vanilla mod.
            assertTrue(
                SteamAchievementBridge.onFrame(
                    encodeUnlockBody(SteamAchievementBridge.MODE_VANILLA, "vanilla-override"),
                    paths,
                    enabled = true,
                    logs::add,
                ) { flushes++ }
            )
            val afterModded = AchievementQueue.read(paths.achievementsQueue)
            assertEquals(listOf("getting-on-track", "steam-all-the-way", "vanilla-override"), afterModded.achievements)
            assertEquals(mapOf("circuits" to 500), afterModded.stats)
            assertEquals(4, flushes)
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
