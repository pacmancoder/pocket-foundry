package app.pocketfoundry.core.steam

import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.AchievementBlocks
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.Stats
import `in`.dragonbra.javasteam.types.KeyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AchievementSyncTest {
    private fun schema(): KeyValue {
        fun bit(bitIndex: Int, name: String, displayName: String): KeyValue = KeyValue("$bitIndex").apply {
            children += KeyValue("bit", bitIndex.toString())
            children += KeyValue("name", name)
            children += KeyValue("display").apply {
                children += KeyValue("name").apply {
                    children += KeyValue("english", displayName)
                }
            }
        }
        return KeyValue("427520").apply {
            children += KeyValue("stats").apply {
                children += KeyValue("1").apply {
                    children += KeyValue("bits").apply {
                        children += bit(0, "getting-on-track", "Getting on track")
                        children += bit(3, "lazy-bastard", "Lazy bastard")
                    }
                }
                children += KeyValue("2").apply {
                    children += KeyValue("bits").apply {
                        children += bit(1, "steam-all-the-way", "Steam all the way")
                    }
                }
            }
        }
    }

    @Test fun `AchievementQueue atomically enqueues, deduplicates, removes, and clears`() {
        val dir = Files.createTempDirectory("pf-ach-q").toFile()
        try {
            val queue = File(dir, "achievements.queue")
            assertTrue(AchievementQueue.read(queue).isEmpty())
            assertTrue(AchievementQueue.enqueue(queue, "getting-on-track"))
            assertFalse(AchievementQueue.enqueue(queue, "getting-on-track"))
            assertTrue(AchievementQueue.enqueue(queue, listOf("lazy-bastard", "getting-on-track", "  ", "smoke-me-a-kipper")))
            assertEquals(listOf("getting-on-track", "lazy-bastard", "smoke-me-a-kipper"), AchievementQueue.read(queue))

            AchievementQueue.remove(queue, listOf("lazy-bastard"))
            assertEquals(listOf("getting-on-track", "smoke-me-a-kipper"), AchievementQueue.read(queue))

            AchievementQueue.remove(queue, listOf("getting-on-track", "smoke-me-a-kipper"))
            assertFalse(queue.exists())

            AchievementQueue.enqueue(queue, "lazy-bastard")
            AchievementQueue.clear(queue)
            assertFalse(queue.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `achievementLocations extracts statId, bitIndex, and displayName`() {
        val locations = AchievementSync.achievementLocations(schema())
        assertEquals(AchievementSync.Location(1, 0, "Getting on track"), locations["getting-on-track"])
        assertEquals(AchievementSync.Location(1, 3, "Lazy bastard"), locations["lazy-bastard"])
        assertEquals(AchievementSync.Location(2, 1, "Steam all the way"), locations["steam-all-the-way"])
        assertTrue(AchievementSync.achievementLocations(KeyValue("empty")).isEmpty())
    }

    @Test fun `unlockedIds combines achievement blocks and stat bitmasks`() {
        val locations = AchievementSync.achievementLocations(schema())
        val blocks = listOf(
            AchievementBlocks(achievementId = 1, unlockTime = listOf(1000, 0, 0, 0)),
        )
        val stats = listOf(
            Stats(statId = 2, statValue = 1 shl 1),
        )
        assertEquals(setOf("getting-on-track", "steam-all-the-way"), AchievementSync.unlockedIds(locations, blocks, stats))
    }

    @Test fun `plan sets only missing bits across multiple stat blocks and reports missing IDs`() {
        val blocks = listOf(
            AchievementBlocks(achievementId = 1, unlockTime = listOf(1000)),
        )
        val plan = AchievementSync.plan(
            toUnlock = listOf("getting-on-track", "lazy-bastard", "steam-all-the-way", "unknown-ach", "lazy-bastard"),
            schemaKeyValues = schema(),
            blocks = blocks,
            stats = emptyList(),
        )
        assertEquals(listOf(1 to ((1 shl 0) or (1 shl 3)), 2 to (1 shl 1)), plan.updates)
        assertEquals(listOf("lazy-bastard", "steam-all-the-way"), plan.unlocked)
        assertEquals(listOf("unknown-ach"), plan.missingFromSchema)
    }

    @Test fun `plan handles empty schema without throwing or producing updates`() {
        val plan = AchievementSync.plan(listOf("getting-on-track"), KeyValue("empty"), emptyList(), emptyList())
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.unlocked.isEmpty())
        assertEquals(listOf("getting-on-track"), plan.missingFromSchema)
    }
}
