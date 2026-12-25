package app.pocketfoundry.core.steam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset

class CloudAchievementsTest {
    @Test fun `achievement file names come from Steam remote storage root or remote folder`() {
        assertEquals("achievements.dat", CloudAchievements.localName("achievements.dat"))
        assertEquals("achievements.dat", CloudAchievements.localName("ACHIEVEMENTS.DAT"))
        assertEquals("achievements.dat", CloudAchievements.localName("remote/achievements.dat"))
        assertEquals("achievements.dat", CloudAchievements.localName("%GameInstall%remote\\achievements.dat"))
        assertEquals("achievements-modded.dat", CloudAchievements.localName("achievements-modded.dat"))
        assertEquals("achievements-modded.dat", CloudAchievements.localName("remote/achievements-modded.dat"))
    }

    @Test fun `other cloud files and nested paths are ignored`() {
        assertNull(CloudAchievements.localName("old/achievements.dat"))
        assertNull(CloudAchievements.localName("achievements.dat.zstd"))
        assertNull(CloudAchievements.localName("blueprint-storage-2.dat.zstd"))
        assertNull(CloudAchievements.localName("%WinAppDataRoaming%Factorio/saves/base.zip"))
    }

    @Test fun `titles and flags match vanilla and modded achievement files`() {
        assertTrue(CloudAchievements.isAchievementFile("achievements.dat"))
        assertTrue(CloudAchievements.isAchievementFile("ACHIEVEMENTS-MODDED.DAT"))
        assertFalse(CloudAchievements.isAchievementFile("base.zip"))
        assertFalse(CloudAchievements.isModded("achievements.dat"))
        assertTrue(CloudAchievements.isModded("achievements-modded.dat"))
        assertEquals("Achievements", CloudAchievements.titleOrNull("achievements.dat"))
        assertEquals("Modded achievements", CloudAchievements.titleOrNull("achievements-modded.dat"))
        assertNull(CloudAchievements.titleOrNull("base.zip"))

        val vanilla = CloudSave("achievements.dat", "achievements.dat", "aa", time = 1, size = 2)
        val modded = CloudSave("achievements-modded.dat", "achievements-modded.dat", "bb", time = 1, size = 2)
        assertTrue(vanilla.isAchievement)
        assertTrue(vanilla.isGameFile)
        assertFalse(vanilla.isBlueprint)
        assertEquals("Achievements", vanilla.title)
        assertTrue(modded.isAchievement)
        assertEquals("Modded achievements", modded.title)
    }

    @Test fun `backups keep file stem, owner, timestamp, and contents`() {
        val dir = Files.createTempDirectory("pf-ach-keep").toFile()
        try {
            val saved = Instant.parse("2026-12-22T21:54:22Z").toEpochMilli()
            assertEquals(
                "achievements-steam-2026-12-22-215422.dat",
                CloudAchievements.backup(dir, CloudAchievements.FILE, CloudAchievements.STEAM, saved, ZoneOffset.UTC).name,
            )
            assertEquals(
                "achievements-modded-phone-2026-12-22-215422.dat",
                CloudAchievements.backup(dir, CloudAchievements.MODDED_FILE, CloudAchievements.PHONE, saved, ZoneOffset.UTC).name,
            )
            val file = File(dir, CloudAchievements.FILE).apply {
                writeBytes(byteArrayOf(4, 5, 6))
                setLastModified(saved)
            }
            CloudAchievements.keep(dir, file)
            val kept = File(dir, CloudAchievements.BACKUPS).listFiles().orEmpty()
            assertEquals(1, kept.size)
            assertEquals(listOf<Byte>(4, 5, 6), kept.single().readBytes().toList())
            assertEquals(saved, kept.single().lastModified())
        } finally {
            dir.deleteRecursively()
        }
    }
}
