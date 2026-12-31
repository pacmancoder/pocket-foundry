package app.pocketfoundry.core.steam

import app.pocketfoundry.core.steam.CloudSaves.Step
import app.pocketfoundry.core.system.Cancel
import app.pocketfoundry.core.system.ZstdCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset

class CloudBlueprintsTest {
    private fun bp(name: String = "blueprint-storage-2.dat", path: String = "$name.zstd", sha: String = "aa") =
        CloudSave(name, path, sha, time = 1, size = 2)

    @Test fun `blueprint library name comes from Steam remote storage path`() {
        assertEquals("blueprint-storage-2.dat", CloudBlueprints.localName("blueprint-storage-2.dat.zstd"))
        assertEquals("blueprint-storage-2.dat", CloudBlueprints.localName("BLUEPRINT-STORAGE-2.DAT.ZSTD"))
        assertEquals("blueprint-storage-2.dat", CloudBlueprints.localName("remote/blueprint-storage-2.dat.zstd"))
        assertEquals("blueprint-storage-2.dat", CloudBlueprints.localName("%GameInstall%remote\\blueprint-storage-2.dat.zstd"))
    }

    @Test fun `other cloud files, legacy 1_1 storage, and backups are ignored`() {
        assertNull(CloudBlueprints.localName("blueprint-storage.dat.zstd"))
        assertNull(CloudBlueprints.localName("blueprint-storage-2.dat"))
        assertNull(CloudBlueprints.localName("blueprint-storage-backup.dat.zstd"))
        assertNull(CloudBlueprints.localName("old/blueprint-storage-2.dat.zstd"))
        assertNull(CloudBlueprints.localName("config.ini"))
        assertNull(CloudBlueprints.localName("%WinAppDataRoaming%Factorio/saves/base.zip"))
    }

    @Test fun `titles and flags match blueprint storage file`() {
        assertTrue(CloudBlueprints.isBlueprint("blueprint-storage-2.dat"))
        assertTrue(CloudBlueprints.isBlueprint("BLUEPRINT-STORAGE-2.DAT"))
        assertFalse(CloudBlueprints.isBlueprint("blueprint-storage.dat"))
        assertFalse(CloudBlueprints.isBlueprint("base.zip"))
        assertEquals("Blueprints", bp().title)
        assertTrue(bp().isBlueprint)
        assertFalse(bp().autosave)
    }

    @Test fun `step compares cloud zstd sha and local dat sha independently`() {
        assertEquals(Step.SAME, CloudBlueprints.step(null, null, null, null))
        assertEquals(Step.SAME, CloudBlueprints.step("z1", "d1", "z1", "d1"))
        assertEquals(Step.GET, CloudBlueprints.step("z1", null, null, null))
        assertEquals(Step.PUT, CloudBlueprints.step(null, "d1", null, null))
        assertEquals(Step.GET, CloudBlueprints.step("z2", "d1", "z1", "d1"))
        assertEquals(Step.PUT, CloudBlueprints.step("z1", "d2", "z1", "d1"))
        assertEquals(Step.BOTH_CHANGED, CloudBlueprints.step("z2", "d2", "z1", "d1"))
        assertEquals(Step.BOTH_CHANGED, CloudBlueprints.step("z1", "d1", null, null))
        assertEquals(Step.DELETED, CloudBlueprints.step(null, "d1", "z1", "d1"))
        assertEquals(Step.DELETED, CloudBlueprints.step("z1", null, "z1", "d1"))
        assertEquals(Step.PUT, CloudBlueprints.step(null, "d2", "z1", "d1"))
        assertEquals(Step.GET, CloudBlueprints.step("z2", null, "z1", "d1"))
    }

    @Test fun `a library started empty because a newer Factorio saved the last one doesn't replace it unasked`() {
        assertEquals(Step.BOTH_CHANGED, CloudBlueprints.step("z1", "d2", "z1", "d1", setAside = "d1"))
        assertEquals(Step.PUT, CloudBlueprints.step("z1", "d3", "z1", "d2", setAside = "d1"))
        assertEquals(Step.SAME, CloudBlueprints.step("z1", "d1", "z1", "d1", setAside = "d1"))
        assertEquals(Step.GET, CloudBlueprints.step("z2", "d1", "z1", "d1", setAside = "d1"))
    }

    @Test fun `localFile returns blueprint-storage-2_dat only when present`() {
        val dir = Files.createTempDirectory("bp").toFile()
        try {
            assertNull(CloudBlueprints.localFile(dir))
            File(dir, "blueprint-storage.dat").writeBytes(byteArrayOf(4))
            assertNull(CloudBlueprints.localFile(dir))
            val modern = File(dir, "blueprint-storage-2.dat").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertEquals(modern, CloudBlueprints.localFile(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `the library that wasn't picked is kept whole, under whose it was and when it was saved`() {
        val dir = Files.createTempDirectory("bp-keep").toFile()
        try {
            val saved = Instant.parse("2026-12-22T21:54:22Z").toEpochMilli()
            assertEquals("steam-2026-12-22-215422.dat", CloudBlueprints.backup(dir, CloudBlueprints.STEAM, saved, ZoneOffset.UTC).name)
            val library = File(dir, CloudBlueprints.FILE).apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(saved) }
            CloudBlueprints.keep(dir, library)
            library.writeBytes(byteArrayOf(9))
            library.setLastModified(saved + 60_000)
            CloudBlueprints.keep(dir, library)
            val kept = File(dir, CloudBlueprints.BACKUPS).listFiles().orEmpty().sortedBy { it.lastModified() }
            assertEquals(listOf(listOf<Byte>(1, 2, 3), listOf<Byte>(9)), kept.map { it.readBytes().toList() })
            assertEquals(saved, kept.first().lastModified())
        } finally {
            dir.deleteRecursively()
        }
    }

    private val vault = object : Vault {
        override fun seal(secret: String) = secret.reversed()
        override fun open(sealed: String): String? = sealed.reversed()
    }

    @Test fun `SteamState keeps syncedCloud across restarts and clears it on sign out`() {
        val file = File(Files.createTempDirectory("steam-bp").toFile(), "steam.json")
        SteamState(file, vault).apply {
            account = SteamState.Account("player", "token-1")
            synced["blueprint-storage-2.dat"] = "local-sha"
            syncedCloud["blueprint-storage-2.dat"] = "cloud-zstd-sha"
            save()
        }
        val again = SteamState(file, vault)
        assertEquals("local-sha", again.synced["blueprint-storage-2.dat"])
        assertEquals("cloud-zstd-sha", again.syncedCloud["blueprint-storage-2.dat"])
        again.signOut()
        with(SteamState(file, vault)) {
            assertEquals(emptyMap<String, String>(), synced)
            assertEquals(emptyMap<String, String>(), syncedCloud)
        }
    }

    @Test fun `packFile reports progress per chunk and hashes the packed output`() {
        val dir = Files.createTempDirectory("bp-pack").toFile()
        try {
            val payload = ByteArray(150_000) { (it * 31).toByte() }
            val source = File(dir, "blueprint-storage-2.dat").apply { writeBytes(payload) }
            val target = File(dir, "out.zstd")
            var pledged: Long? = null
            val passthrough = object : ZstdCodec {
                override fun decompress(input: InputStream) = input
                override fun compress(output: OutputStream, pledgedSize: Long?): OutputStream {
                    pledged = pledgedSize
                    return output
                }
            }
            val ticks = ArrayList<Long>()
            val sha = CloudSync.packFile(source, target, passthrough, Cancel()) { ticks += it }
            assertEquals(payload.size.toLong(), pledged)
            assertEquals(listOf(65_536L, 131_072L, 150_000L), ticks)
            assertArrayEquals(payload, target.readBytes())
            val expectedSha = CloudSaves.hex(MessageDigest.getInstance("SHA-1").digest(payload))
            assertEquals(expectedSha, sha)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `copyBlock streams slice bytes and reports progress per chunk`() {
        val dir = Files.createTempDirectory("bp-block").toFile()
        try {
            val payload = ByteArray(200_000) { (it % 251).toByte() }
            val file = File(dir, "upload.bin").apply { writeBytes(payload) }
            val out = ByteArrayOutputStream()
            val ticks = ArrayList<Long>()
            RandomAccessFile(file, "r").use { raf ->
                CloudSync.copyBlock(raf, offset = 10_000L, length = 150_000, output = out, cancel = Cancel()) { ticks += it }
            }
            assertEquals(listOf(65_536L, 131_072L, 150_000L), ticks)
            assertArrayEquals(payload.copyOfRange(10_000, 160_000), out.toByteArray())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `hashFile reports progress per chunk and stops on cancel`() {
        val dir = Files.createTempDirectory("bp-hash").toFile()
        try {
            val payload = ByteArray(150_000) { (it * 17).toByte() }
            val file = File(dir, "base.zip").apply { writeBytes(payload) }
            val ticks = ArrayList<Long>()
            val sha = CloudSync.hashFile(file, Cancel()) { ticks += it }
            assertEquals(listOf(65_536L, 131_072L, 150_000L), ticks)
            assertEquals(CloudSaves.hex(MessageDigest.getInstance("SHA-1").digest(payload)), sha)

            val cancel = Cancel()
            var cancelled = false
            try {
                CloudSync.hashFile(file, cancel) { cancel.ask() }
            } catch (_: Cancel.Cancelled) {
                cancelled = true
            }
            assertTrue(cancelled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `transferProgress uses one bar for a single file and two bars for multiple files`() {
        val single = CloudSync.transferProgress(
            verb = "Uploading", fileIndex = 1, totalFiles = 1,
            overallDone = 0L, overallTotal = 100L,
            action = "Uploading", title = "Blueprints", fileDone = 40L, fileTotal = 100L,
        )
        assertEquals("Uploading Blueprints", single.text)
        assertEquals(0.4f, single.done!!, 0.001f)
        assertNull(single.detailText)
        assertNull(single.detailDone)

        val multi = CloudSync.transferProgress(
            verb = "Syncing", fileIndex = 2, totalFiles = 3,
            overallDone = 100L, overallTotal = 400L,
            action = "Downloading", title = "base", fileDone = 50L, fileTotal = 200L,
        )
        assertEquals("Syncing 2 of 3", multi.text)
        assertEquals(0.375f, multi.done!!, 0.001f)
        assertEquals("Downloading base", multi.detailText)
        assertEquals(0.25f, multi.detailDone!!, 0.001f)
    }

    @Test fun `Cancel runs all registered onAsk hooks and honors unsubscribe`() {
        val cancel = Cancel()
        val fired = ArrayList<String>()
        cancel.onAsk { fired += "steam" }
        val clearHttp = cancel.onAsk { fired += "http-finished" }
        clearHttp()
        cancel.onAsk { fired += "http-active" }
        cancel.ask()
        assertEquals(listOf("steam", "http-active"), fired)
    }

    @Test fun `upload failure cleanup skips Steam RPCs once cancelled or disconnected`() {
        val live = Cancel()
        assertTrue(CloudSync.shouldCleanUp(live, connectionClosed = false))
        assertFalse(CloudSync.shouldCleanUp(live, connectionClosed = true))
        live.ask()
        assertFalse(CloudSync.shouldCleanUp(live, connectionClosed = false))
    }

    @Test fun `packFile and copyBlock stop cleanly on cancel`() {
        val dir = Files.createTempDirectory("bp-cancel").toFile()
        try {
            val payload = ByteArray(150_000) { it.toByte() }
            val source = File(dir, "blueprint-storage-2.dat").apply { writeBytes(payload) }
            val target = File(dir, "out.zstd")
            val passthrough = object : ZstdCodec {
                override fun decompress(input: InputStream) = input
                override fun compress(output: OutputStream, pledgedSize: Long?) = output
            }

            val packCancel = Cancel()
            var packCancelled = false
            try {
                CloudSync.packFile(source, target, passthrough, packCancel) { packCancel.ask() }
            } catch (_: Cancel.Cancelled) {
                packCancelled = true
            }
            assertTrue(packCancelled)

            val blockCancel = Cancel()
            var blockCancelled = false
            RandomAccessFile(source, "r").use { raf ->
                try {
                    CloudSync.copyBlock(raf, 0L, payload.size, ByteArrayOutputStream(), blockCancel) { blockCancel.ask() }
                } catch (_: Cancel.Cancelled) {
                    blockCancelled = true
                }
            }
            assertTrue(blockCancelled)
        } finally {
            dir.deleteRecursively()
        }
    }
}
