package app.pocketfoundry.core.steam

import app.pocketfoundry.core.system.Cancel
import `in`.dragonbra.javasteam.base.PacketClientMsgProtobuf
import `in`.dragonbra.javasteam.enums.EMsg
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.AchievementBlocks
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.Stats
import `in`.dragonbra.javasteam.types.KeyValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AchievementSyncTest {
    private fun achievementBit(
        bitIndex: Int,
        name: String,
        displayName: String? = null,
        displayChildren: List<Pair<String, String>>? = null,
        progressOperand: String? = null,
        progressMax: String? = null,
    ): KeyValue = KeyValue("$bitIndex").apply {
        children += KeyValue("bit", bitIndex.toString())
        children += KeyValue("name", name)
        if (displayName != null || displayChildren != null) {
            children += KeyValue("display").apply {
                children += if (displayChildren != null) {
                    KeyValue("name").apply {
                        for ((lang, text) in displayChildren) {
                            children += KeyValue(lang, text)
                        }
                    }
                } else {
                    KeyValue("name", displayName!!)
                }
            }
        }
        if (progressOperand != null && progressMax != null) {
            children += KeyValue("progress").apply {
                children += KeyValue("max_val", progressMax)
                children += KeyValue("value").apply {
                    children += KeyValue("operand1", progressOperand)
                }
            }
        }
    }

    private fun intStatDef(
        id: Int,
        name: String,
        type: String = "1",
        incrementOnly: Int = 0,
        permission: Int = 0,
        min: Int? = null,
        max: Int? = null,
        maxChange: Int? = null,
    ): KeyValue = KeyValue("$id").apply {
        children += KeyValue("name", name)
        children += KeyValue("type", type)
        if (incrementOnly != 0) children += KeyValue("incrementonly", incrementOnly.toString())
        if (permission != 0) children += KeyValue("permission", permission.toString())
        if (min != null) children += KeyValue("min", min.toString())
        if (max != null) children += KeyValue("max", max.toString())
        if (maxChange != null) children += KeyValue("maxchange", maxChange.toString())
    }

    private fun schema(): KeyValue = KeyValue("427520").apply {
        children += KeyValue("stats").apply {
            children += KeyValue("-1").apply {
                children += KeyValue("bits").apply {
                    children += achievementBit(0, "invalid-neg", displayChildren = listOf("english" to "Invalid"))
                }
            }
            children += KeyValue("0").apply {
                children += KeyValue("bits").apply {
                    children += achievementBit(0, "zero-block", displayName = "Zero block")
                    children += achievementBit(31, "top-bit", displayChildren = listOf("german" to "Oberstes Bit"))
                }
            }
            children += KeyValue("1").apply {
                children += KeyValue("bits").apply {
                    children += achievementBit(
                        0,
                        "getting-on-track",
                        displayChildren = listOf("english" to "Getting on track"),
                    )
                    children += achievementBit(
                        3,
                        "lazy-bastard",
                        displayChildren = listOf("english" to "Lazy bastard"),
                    )
                }
            }
            children += KeyValue("2").apply {
                children += KeyValue("bits").apply {
                    children += achievementBit(
                        1,
                        "steam-all-the-way",
                        displayChildren = listOf("english" to "Steam all the way"),
                        progressOperand = "circuits",
                        progressMax = "10000.0",
                    )
                    children += achievementBit(
                        2,
                        "big-jump",
                        displayChildren = listOf("english" to "Big jump"),
                        progressOperand = "capped-stat",
                        progressMax = "500",
                    )
                }
            }
            children += intStatDef(10, "circuits", incrementOnly = 1, min = 0, max = 20000)
            children += intStatDef(11, "capped-stat", maxChange = 100, min = 0, max = 1000)
            children += intStatDef(12, "server-only", permission = 1)
            children += intStatDef(13, "float-stat", type = "2")
        }
    }

    @Test fun `AchievementQueue atomically enqueues achievements and stats, preserves newer stats, and clears part`() {
        val dir = Files.createTempDirectory("pf-ach-q").toFile()
        try {
            val queue = File(dir, "pocketfoundry-achievements.queue")
            assertTrue(AchievementQueue.read(queue).isEmpty)

            assertTrue(AchievementQueue.enqueue(queue, "getting-on-track"))
            assertFalse(AchievementQueue.enqueue(queue, "getting-on-track"))
            assertTrue(
                AchievementQueue.enqueue(
                    queue,
                    listOf("lazy-bastard", "getting-on-track", "  ", "smoke-me-a-kipper", "stat:bad=1", "has=eq", "bad\nline", "has space"),
                )
            )
            assertFalse(AchievementQueue.enqueueStat(queue, "stat:bad", 1))
            assertFalse(AchievementQueue.enqueueStat(queue, "bad=name", 1))
            assertFalse(AchievementQueue.enqueueStat(queue, "bad\rname", 1))
            assertFalse(AchievementQueue.enqueueStat(queue, "has space", 1))
            assertTrue(AchievementQueue.enqueueStat(queue, "circuits", 100))
            assertFalse(AchievementQueue.enqueueStat(queue, "circuits", 100))
            assertTrue(AchievementQueue.enqueueStat(queue, "iron-plates", 20))

            val pending = AchievementQueue.read(queue)
            assertFalse(pending.isEmpty)
            assertEquals(listOf("getting-on-track", "lazy-bastard", "smoke-me-a-kipper"), pending.achievements)
            assertEquals(mapOf("circuits" to 100, "iron-plates" to 20), pending.stats)

            // Concurrent update bumps "circuits" before removal snapshot is processed.
            assertTrue(AchievementQueue.enqueueStat(queue, "circuits", 250))
            AchievementQueue.remove(queue, listOf("lazy-bastard"), mapOf("circuits" to 100, "iron-plates" to 20))
            val afterRemove = AchievementQueue.read(queue)
            assertEquals(listOf("getting-on-track", "smoke-me-a-kipper"), afterRemove.achievements)
            assertEquals(mapOf("circuits" to 250), afterRemove.stats)

            // Stale .part file is cleaned when queue becomes empty.
            val stalePart = File(queue.path + ".part").apply { writeText("stale") }
            AchievementQueue.remove(queue, listOf("getting-on-track", "smoke-me-a-kipper"), mapOf("circuits" to 250))
            assertFalse(queue.exists())
            assertFalse(stalePart.exists())

            AchievementQueue.enqueue(queue, "lazy-bastard")
            val part = File(queue.path + ".part").apply { writeText("stale") }
            AchievementQueue.clear(queue)
            assertFalse(queue.exists())
            assertFalse(part.exists())

            // Unreadable existing path (directory) is preserved without overwriting or deleting.
            val unreadableDir = File(dir, "unreadable.queue").apply { mkdirs() }
            assertFalse(AchievementQueue.enqueue(unreadableDir, "getting-on-track"))
            assertFalse(AchievementQueue.enqueueStat(unreadableDir, "circuits", 10))
            AchievementQueue.remove(unreadableDir, listOf("getting-on-track"), mapOf("circuits" to 10))
            assertTrue(unreadableDir.isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `achievementLocations handles statId 0, bit 31, display fallbacks, and progress links`() {
        val locations = AchievementSync.achievementLocations(schema())
        assertNull(locations["invalid-neg"])
        assertEquals(AchievementSync.Location(0, 0, "Zero block"), locations["zero-block"])
        assertEquals(AchievementSync.Location(0, 31, "Oberstes Bit"), locations["top-bit"])
        assertEquals(AchievementSync.Location(1, 0, "Getting on track"), locations["getting-on-track"])
        assertEquals(
            AchievementSync.Location(2, 1, "Steam all the way", AchievementSync.ProgressLink("circuits", 10000)),
            locations["steam-all-the-way"],
        )
        assertTrue(AchievementSync.achievementLocations(KeyValue("empty")).isEmpty())
    }

    @Test fun `unlockedIds combines achievement blocks and stat bitmasks including statId 0 and bit 31`() {
        val locations = AchievementSync.achievementLocations(schema())
        val blocks = listOf(
            AchievementBlocks(achievementId = 0, unlockTime = List(32) { if (it == 31) 1234 else 0 }),
            AchievementBlocks(achievementId = 1, unlockTime = listOf(1000, 0, 0, 0)),
        )
        val stats = listOf(
            Stats(statId = 0, statValue = 1),
            Stats(statId = 2, statValue = 1 shl 1),
        )
        assertEquals(
            setOf("zero-block", "top-bit", "getting-on-track", "steam-all-the-way"),
            AchievementSync.unlockedIds(locations, blocks, stats),
        )
    }

    @Test fun `statDefinitions and plan apply progress links and stat constraints`() {
        val defs = AchievementSync.statDefinitions(schema())
        assertEquals(
            AchievementSync.StatDef(10, isInt = true, incrementOnly = true, minValue = 0, maxValue = 20000, maxChange = null, clientWritable = true),
            defs["circuits"],
        )
        assertEquals(
            AchievementSync.StatDef(11, isInt = true, incrementOnly = false, minValue = 0, maxValue = 1000, maxChange = 100, clientWritable = true),
            defs["capped-stat"],
        )
        assertFalse(defs["server-only"]!!.clientWritable)
        assertFalse(defs["float-stat"]!!.isInt)

        val blocks = listOf(AchievementBlocks(achievementId = 1, unlockTime = listOf(1000)))
        val currentStats = listOf(Stats(statId = 11, statValue = 10))
        val plan = AchievementSync.plan(
            toUnlock = listOf("getting-on-track", "lazy-bastard", "steam-all-the-way", "big-jump", "unknown-ach", "lazy-bastard"),
            schemaKeyValues = schema(),
            blocks = blocks,
            stats = currentStats,
            statInputs = mapOf("server-only" to 5, "float-stat" to 5),
        )
        assertEquals(listOf(1 to ((1 shl 0) or (1 shl 3)), 2 to ((1 shl 1) or (1 shl 2))), plan.achievementUpdates)
        // Progress link bumps "circuits" to 10000; "big-jump" auto-bump is skipped because 490 > maxChange (100).
        assertEquals(listOf(10 to 10000), plan.statUpdates)
        assertEquals(listOf("lazy-bastard", "steam-all-the-way", "big-jump"), plan.unlocked)
        assertEquals(listOf("unknown-ach"), plan.missingFromSchema)
        assertEquals(listOf("server-only", "float-stat"), plan.missingStatsFromSchema)

        // Explicit stat inputs clamp to maxChange and keep capped stats uncompleted.
        val statPlan = AchievementSync.plan(
            toUnlock = emptyList(),
            schemaKeyValues = schema(),
            blocks = emptyList(),
            stats = listOf(Stats(statId = 10, statValue = 500), Stats(statId = 11, statValue = 200)),
            statInputs = mapOf("circuits" to 100, "capped-stat" to 900),
        )
        assertTrue(statPlan.achievementUpdates.isEmpty())
        assertEquals(listOf(11 to 300), statPlan.statUpdates)
        assertEquals(setOf("circuits"), statPlan.completedStats)

        // Float-formatted stat bounds and incrementonly parse cleanly, and non-numeric permission fails closed.
        val floatSchema = KeyValue("427520").apply {
            children += KeyValue("stats").apply {
                children += KeyValue("20").apply {
                    children += KeyValue("name", "float-bounds")
                    children += KeyValue("type", "1")
                    children += KeyValue("min", "0.0")
                    children += KeyValue("max", "100.0")
                    children += KeyValue("maxchange", "25.0")
                    children += KeyValue("permission", "invalid")
                }
                children += KeyValue("21").apply {
                    children += KeyValue("name", "float-writable")
                    children += KeyValue("type", "1")
                    children += KeyValue("incrementonly", "1.0")
                    children += KeyValue("min", "0.0")
                    children += KeyValue("max", "100.0")
                    children += KeyValue("maxchange", "25.0")
                }
            }
        }
        val floatDefs = AchievementSync.statDefinitions(floatSchema)
        assertFalse(floatDefs["float-bounds"]!!.clientWritable)
        assertEquals(0, floatDefs["float-bounds"]!!.minValue)
        assertEquals(100, floatDefs["float-bounds"]!!.maxValue)
        assertEquals(25, floatDefs["float-bounds"]!!.maxChange)
        assertTrue(floatDefs["float-writable"]!!.clientWritable)
        assertTrue(floatDefs["float-writable"]!!.incrementOnly)

        // Older lower explicit stat input never overwrites an unlocked achievement's ProgressLink maxVal.
        val linkSchema = KeyValue("427520").apply {
            children += KeyValue("stats").apply {
                children += KeyValue("1").apply {
                    children += KeyValue("bits").apply {
                        children += achievementBit(0, "reach-50", progressOperand = "counter", progressMax = "50")
                        children += achievementBit(1, "reach-25-cap", progressOperand = "capped", progressMax = "25")
                        children += achievementBit(2, "reach-40-cap", progressOperand = "capped", progressMax = "40")
                        children += achievementBit(3, "reach-50-cap", progressOperand = "capped", progressMax = "50")
                        children += achievementBit(4, "reach-clamped", progressOperand = "bounded", progressMax = "200")
                    }
                }
                children += intStatDef(30, "counter", incrementOnly = 0)
                children += intStatDef(31, "capped", maxChange = 20)
                children += intStatDef(32, "bounded", incrementOnly = 0, min = 100, max = 150, maxChange = 20)
            }
        }
        val linkPlan = AchievementSync.plan(
            toUnlock = listOf("reach-50"),
            schemaKeyValues = linkSchema,
            blocks = emptyList(),
            stats = listOf(Stats(30, 10)),
            statInputs = mapOf("counter" to 12),
        )
        assertEquals(listOf(30 to 50), linkPlan.statUpdates)

        // ProgressLink never downgrades a non-incrementOnly stat whose current value already exceeds maxValue.
        val noDowngradePlan = AchievementSync.plan(
            toUnlock = listOf("reach-clamped"),
            schemaKeyValues = linkSchema,
            blocks = emptyList(),
            stats = listOf(Stats(32, 180)),
        )
        assertTrue(noDowngradePlan.statUpdates.isEmpty())

        // maxChange step that would still fall below minValue is skipped instead of emitting an out-of-bounds value.
        val belowMinPlan = AchievementSync.plan(
            toUnlock = emptyList(),
            schemaKeyValues = linkSchema,
            blocks = emptyList(),
            stats = listOf(Stats(32, 0)),
            statInputs = mapOf("bounded" to 150),
        )
        assertTrue(belowMinPlan.statUpdates.isEmpty())
        assertEquals(setOf("bounded"), belowMinPlan.completedStats)

        // maxChange is checked against server baseline (10), not in-plan updatedStatValues (30).
        val inputPlusLinkPlan = AchievementSync.plan(
            toUnlock = listOf("reach-50-cap"),
            schemaKeyValues = linkSchema,
            blocks = emptyList(),
            stats = listOf(Stats(31, 10)),
            statInputs = mapOf("capped" to 100),
        )
        assertEquals(listOf(31 to 30), inputPlusLinkPlan.statUpdates)

        // Multiple ProgressLinks on one stat also enforce maxChange against server baseline (10).
        val twoLinksPlan = AchievementSync.plan(
            toUnlock = listOf("reach-25-cap", "reach-40-cap"),
            schemaKeyValues = linkSchema,
            blocks = emptyList(),
            stats = listOf(Stats(31, 10)),
        )
        assertEquals(listOf(31 to 25), twoLinksPlan.statUpdates)

        val emptyPlan = AchievementSync.plan(listOf("getting-on-track"), KeyValue("empty"), emptyList(), emptyList())
        assertTrue(emptyPlan.updates.isEmpty())
        assertTrue(emptyPlan.unlocked.isEmpty())
        assertEquals(listOf("getting-on-track"), emptyPlan.missingFromSchema)
    }

    @Test fun `flushQueue handles statsOutOfDate retry, partial cleanup, failedValidation, maxChange stepping, fallback, empty schema, and drops`() {
        val dir = Files.createTempDirectory("pf-ach-flush").toFile()
        try {
            val s = schema()

            // 1. Empty schema preserves queue and warns.
            val emptyQ = File(dir, "empty.queue")
            AchievementQueue.enqueue(emptyQ, "getting-on-track")
            val emptyOutcome = AchievementSync.flushQueue(
                emptyQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 1, schemaKeyValues = KeyValue("empty")) },
                store = { _, _ -> throw AssertionError("store must not be called") },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertTrue(emptyOutcome.unlocked.isEmpty())
            assertNotNull(emptyOutcome.warning)
            assertEquals(listOf("getting-on-track"), AchievementQueue.read(emptyQ).achievements)

            // 2. Unknown achievement and non-writable stat are dropped.
            val dropQ = File(dir, "drop.queue")
            AchievementQueue.enqueue(dropQ, "not-in-schema")
            AchievementQueue.enqueueStat(dropQ, "server-only", 42)
            AchievementQueue.enqueueStat(dropQ, "float-stat", 7)
            val dropOutcome = AchievementSync.flushQueue(
                dropQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 1, schemaKeyValues = s) },
                store = { _, _ -> throw AssertionError("store must not be called") },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertTrue(dropOutcome.unlocked.isEmpty())
            assertNull(dropOutcome.warning)
            assertTrue(AchievementQueue.read(dropQ).isEmpty)

            // 3. statsOutOfDate retry + partial already-unlocked cleanup on retry.
            val retryQ = File(dir, "retry.queue")
            AchievementQueue.enqueue(retryQ, listOf("getting-on-track", "lazy-bastard"))
            var fetches = 0
            val stores = ArrayList<Pair<Int, List<Pair<Int, Int>>>>()
            val retryOutcome = AchievementSync.flushQueue(
                retryQ,
                fetch = {
                    fetches++
                    if (fetches == 1) {
                        AchievementSync.StatsSnapshot(EResult.OK, crcStats = 11, schemaKeyValues = s)
                    } else {
                        AchievementSync.StatsSnapshot(
                            EResult.OK,
                            crcStats = 22,
                            schemaKeyValues = s,
                            achievementBlocks = listOf(AchievementBlocks(1, listOf(1000))),
                        )
                    }
                },
                store = { crc, updates ->
                    stores += crc to updates
                    if (stores.size == 1) AchievementSync.StoreOutcome(EResult.Fail, statsOutOfDate = true)
                    else AchievementSync.StoreOutcome(EResult.OK)
                },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertEquals(2, fetches)
            assertEquals(2, stores.size)
            assertEquals(listOf("Lazy bastard"), retryOutcome.unlocked)
            assertNull(retryOutcome.warning)
            assertTrue(AchievementQueue.read(retryQ).isEmpty)

            // 4. failedValidation on EResult.OK keeps failed achievement block and removes succeeded block.
            val partialQ = File(dir, "partial.queue")
            AchievementQueue.enqueue(partialQ, listOf("zero-block", "getting-on-track"))
            val partialLogs = ArrayList<String>()
            val partialOutcome = AchievementSync.flushQueue(
                partialQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 3, schemaKeyValues = s) },
                store = { _, _ -> AchievementSync.StoreOutcome(EResult.OK, failedValidation = listOf(1)) },
                cancel = Cancel(),
                log = { warn, msg -> if (warn) partialLogs += msg },
            )
            assertEquals(listOf("Zero block"), partialOutcome.unlocked)
            assertNotNull(partialOutcome.warning)
            assertTrue(partialLogs.any { it.contains("failedValidation") })
            assertEquals(listOf("getting-on-track"), AchievementQueue.read(partialQ).achievements)

            // 5. Stat-only failedValidation logs warning, returns user warning, and drops rejected stat so it won't loop.
            val badStatQ = File(dir, "bad-stat.queue")
            AchievementQueue.enqueueStat(badStatQ, "capped-stat", 50)
            val statLogs = ArrayList<String>()
            val badStatOutcome = AchievementSync.flushQueue(
                badStatQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 4, schemaKeyValues = s) },
                store = { _, _ -> AchievementSync.StoreOutcome(EResult.OK, failedValidation = listOf(11)) },
                cancel = Cancel(),
                log = { warn, msg -> if (warn) statLogs += msg },
            )
            assertEquals("Some Steam achievement stats couldn't be updated.", badStatOutcome.warning)
            assertTrue(statLogs.any { it.contains("failedValidation") })
            assertTrue(AchievementQueue.read(badStatQ).isEmpty)

            // 6. Non-OK failure on stat-only flush uses stats wording.
            val statFailQ = File(dir, "stat-fail.queue")
            AchievementQueue.enqueueStat(statFailQ, "capped-stat", 50)
            val statFailOutcome = AchievementSync.flushQueue(
                statFailQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 4, schemaKeyValues = s) },
                store = { _, _ -> AchievementSync.StoreOutcome(EResult.InvalidParam) },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertEquals("Couldn't update Steam achievement stats (InvalidParam).", statFailOutcome.warning)

            // 7. maxChange-clamped stat stays queued until reaching target over multiple flushes.
            val stepQ = File(dir, "step.queue")
            AchievementQueue.enqueueStat(stepQ, "capped-stat", 150)
            var currentCapped = 0
            val sentValues = ArrayList<Int>()
            repeat(2) {
                val out = AchievementSync.flushQueue(
                    stepQ,
                    fetch = {
                        AchievementSync.StatsSnapshot(
                            EResult.OK,
                            crcStats = 6,
                            schemaKeyValues = s,
                            stats = listOf(Stats(11, currentCapped)),
                        )
                    },
                    store = { _, updates ->
                        val next = updates.single { it.first == 11 }.second
                        sentValues += next
                        currentCapped = next
                        AchievementSync.StoreOutcome(EResult.OK)
                    },
                    cancel = Cancel(),
                    log = { _, _ -> },
                )
                assertNull(out.warning)
                if (it == 0) assertEquals(mapOf("capped-stat" to 150), AchievementQueue.read(stepQ).stats)
            }
            assertEquals(listOf(100, 150), sentValues)
            assertTrue(AchievementQueue.read(stepQ).isEmpty)

            // 8. Transient failure on combined store retries achievements only and preserves stats for next sync.
            val fallbackQ = File(dir, "fallback.queue")
            AchievementQueue.enqueue(fallbackQ, "getting-on-track")
            AchievementQueue.enqueueStat(fallbackQ, "capped-stat", 50)
            val fallbackCalls = ArrayList<List<Pair<Int, Int>>>()
            val fallbackOutcome = AchievementSync.flushQueue(
                fallbackQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 5, schemaKeyValues = s) },
                store = { _, updates ->
                    fallbackCalls += updates
                    if (fallbackCalls.size == 1) AchievementSync.StoreOutcome(EResult.Busy)
                    else AchievementSync.StoreOutcome(EResult.OK)
                },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertEquals(2, fallbackCalls.size)
            assertEquals(listOf(1 to 1, 11 to 50), fallbackCalls[0])
            assertEquals(listOf(1 to 1), fallbackCalls[1])
            assertEquals(listOf("Getting on track"), fallbackOutcome.unlocked)
            assertNotNull(fallbackOutcome.warning)
            val remaining = AchievementQueue.read(fallbackQ)
            assertTrue(remaining.achievements.isEmpty())
            assertEquals(mapOf("capped-stat" to 50), remaining.stats)

            // 9. Permanent InvalidParam on combined store retries achievements only and drops the rejected stat.
            val invalidCombinedQ = File(dir, "invalid-combined.queue")
            AchievementQueue.enqueue(invalidCombinedQ, "getting-on-track")
            AchievementQueue.enqueueStat(invalidCombinedQ, "capped-stat", 50)
            var invalidCombinedCalls = 0
            val invalidCombinedOutcome = AchievementSync.flushQueue(
                invalidCombinedQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 6, schemaKeyValues = s) },
                store = { _, _ ->
                    invalidCombinedCalls++
                    if (invalidCombinedCalls == 1) AchievementSync.StoreOutcome(EResult.InvalidParam)
                    else AchievementSync.StoreOutcome(EResult.OK)
                },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertEquals(listOf("Getting on track"), invalidCombinedOutcome.unlocked)
            assertTrue(AchievementQueue.read(invalidCombinedQ).isEmpty)

            // 10. Stat-only InvalidParam (not statsOutOfDate) drops poison stat instead of failing every future sync.
            val invalidStatQ = File(dir, "invalid-stat.queue")
            AchievementQueue.enqueueStat(invalidStatQ, "capped-stat", 50)
            val invalidStatOutcome = AchievementSync.flushQueue(
                invalidStatQ,
                fetch = { AchievementSync.StatsSnapshot(EResult.OK, crcStats = 7, schemaKeyValues = s) },
                store = { _, _ -> AchievementSync.StoreOutcome(EResult.InvalidParam) },
                cancel = Cancel(),
                log = { _, _ -> },
            )
            assertNotNull(invalidStatOutcome.warning)
            assertTrue(AchievementQueue.read(invalidStatQ).isEmpty)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `StoreUserStatsCallback falls back to Fail on unknown EResult and preserves uint32 bit 31`() {
        fun varint(value: Long): ByteArray {
            val out = ArrayList<Byte>()
            var v = value
            do {
                var b = (v and 0x7FL).toInt()
                v = v ushr 7
                if (v != 0L) b = b or 0x80
                out += b.toByte()
            } while (v != 0L)
            return out.toByteArray()
        }
        fun le32(value: Int): ByteArray = byteArrayOf(
            (value and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 24) and 0xFF).toByte(),
        )
        val failedEntry = byteArrayOf(0x08) + varint(1L shl 31)
        val body = byteArrayOf(0x10) + varint(999_999L) +
            byteArrayOf(0x22) + varint(failedEntry.size.toLong()) + failedEntry +
            byteArrayOf(0x28, 0x01)
        val packet = le32(EMsg.ClientStoreUserStatsResponse.code() or 0x80000000.toInt()) + le32(0) + body
        val callback = StoreUserStatsCallback(PacketClientMsgProtobuf(EMsg.ClientStoreUserStatsResponse, packet))
        assertEquals(EResult.Fail, callback.result)
        assertTrue(callback.statsOutOfDate)
        assertEquals(listOf(1 shl 31), callback.failedValidation)
    }
}
