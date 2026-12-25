package app.pocketfoundry.core.steam

import app.pocketfoundry.core.system.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SteamAchievementBridgeTest {
    @Test fun `parseEvent accepts valid vanilla, modded, and unknown lines and rejects malformed ones`() {
        assertEquals(
            SteamAchievementBridge.Event(SteamAchievementBridge.ModMode.VANILLA, "getting-on-track"),
            SteamAchievementBridge.parseEvent("U V getting-on-track"),
        )
        assertEquals(
            SteamAchievementBridge.Event(SteamAchievementBridge.ModMode.MODDED, "lazy-bastard"),
            SteamAchievementBridge.parseEvent("U M lazy-bastard\n"),
        )
        assertEquals(
            SteamAchievementBridge.Event(SteamAchievementBridge.ModMode.UNKNOWN, "ach_1.2-beta"),
            SteamAchievementBridge.parseEvent("  U U ach_1.2-beta  "),
        )
        assertNull(SteamAchievementBridge.parseEvent(""))
        assertNull(SteamAchievementBridge.parseEvent("X V getting-on-track"))
        assertNull(SteamAchievementBridge.parseEvent("U Z getting-on-track"))
        assertNull(SteamAchievementBridge.parseEvent("U V two words"))
        assertNull(SteamAchievementBridge.parseEvent("U V bad\tid"))
        assertNull(SteamAchievementBridge.parseEvent("U V bad!id"))
        assertNull(SteamAchievementBridge.parseEvent("U V " + "a".repeat(129)))
    }

    @Test fun `hasNonVanillaMods recognizes vanilla DLCs and flags enabled non-vanilla mods`() {
        val dir = Files.createTempDirectory("pf-mods").toFile()
        try {
            assertFalse(SteamAchievementBridge.hasNonVanillaMods(dir))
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

    @Test fun `environment enables LD_PRELOAD only when toggle is on and library exists`() {
        val root = Files.createTempDirectory("pf-steam-env").toFile()
        try {
            val paths = Paths(File(root, "files"), File(root, "lib"))
            assertTrue(SteamAchievementBridge.environment(paths, enabled = false).isEmpty())
            assertTrue(SteamAchievementBridge.environment(paths, enabled = true).isEmpty())

            paths.steamAchievements.parentFile!!.mkdirs()
            paths.steamAchievements.writeBytes(byteArrayOf(1))
            assertTrue(SteamAchievementBridge.environment(paths, enabled = false).isEmpty())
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

    @Test fun `onLine skips disabled or modded events and queues vanilla ones`() {
        val root = Files.createTempDirectory("pf-steam-line").toFile()
        try {
            val paths = Paths(File(root, "files"), File(root, "lib"))
            var flushes = 0
            val logs = ArrayList<String>()

            assertFalse(SteamAchievementBridge.onLine("U V getting-on-track", paths, enabled = false, logs::add) { flushes++ })
            assertFalse(SteamAchievementBridge.onLine("U M lazy-bastard", paths, enabled = true, logs::add) { flushes++ })
            assertTrue(AchievementQueue.read(paths.achievementsQueue).isEmpty())
            assertEquals(0, flushes)

            assertTrue(SteamAchievementBridge.onLine("U V getting-on-track", paths, enabled = true, logs::add) { flushes++ })
            assertTrue(SteamAchievementBridge.onLine("U U steam-all-the-way", paths, enabled = true, logs::add) { flushes++ })
            assertEquals(listOf("getting-on-track", "steam-all-the-way"), AchievementQueue.read(paths.achievementsQueue))
            assertEquals(2, flushes)

            paths.mods.mkdirs()
            File(paths.mods, "mod-list.json").writeText("""{"mods":[{"name":"base","enabled":true},{"name":"bob","enabled":true}]}""")
            assertFalse(SteamAchievementBridge.onLine("U U modded-test", paths, enabled = true, logs::add) { flushes++ })
            assertEquals(listOf("getting-on-track", "steam-all-the-way"), AchievementQueue.read(paths.achievementsQueue))
            assertEquals(2, flushes)
        } finally {
            root.deleteRecursively()
        }
    }
}
