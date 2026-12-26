package app.pocketfoundry.core.steam

import android.util.Log
import app.pocketfoundry.core.steam.CloudSaves.FACTORIO
import app.pocketfoundry.core.system.Cancel
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.AchievementBlocks
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.Stats
import `in`.dragonbra.javasteam.types.KeyValue
import java.io.File
import java.util.Locale

/** Unlocks queued Factorio achievements and updates eligible Steam stats via JavaSteam's user stats messages. */
object AchievementSync {
    internal data class ProgressLink(val statName: String, val maxVal: Int)

    internal data class Location(
        val statId: Int,
        val bitIndex: Int,
        val displayName: String?,
        val progress: ProgressLink? = null,
    )

    internal data class StatDef(
        val statId: Int,
        val isInt: Boolean,
        val incrementOnly: Boolean,
        val minValue: Int?,
        val maxValue: Int?,
        val maxChange: Int?,
        val clientWritable: Boolean,
    )

    internal class Plan(
        val achievementUpdates: List<Pair<Int, Int>>,
        val statUpdates: List<Pair<Int, Int>>,
        val unlocked: List<String>,
        val appliedStats: Map<String, Int>,
        val completedStats: Set<String>,
        val missingFromSchema: List<String>,
        val missingStatsFromSchema: List<String>,
    ) {
        val updates: List<Pair<Int, Int>> get() = achievementUpdates + statUpdates
    }

    internal data class StatsSnapshot(
        val result: EResult,
        val crcStats: Int = 0,
        val schemaKeyValues: KeyValue = KeyValue(),
        val achievementBlocks: List<AchievementBlocks> = emptyList(),
        val stats: List<Stats> = emptyList(),
    )

    internal data class StoreOutcome(
        val result: EResult,
        val statsOutOfDate: Boolean = false,
        val failedValidation: List<Int> = emptyList(),
    )

    class Outcome(val unlocked: List<String>, val warning: String? = null)

    /** Serializes live unlock flushes against CloudSync so two ClientStoreUserStats2 writes never overlap. */
    internal val flushLock = Any()

    fun flushQueue(queueFile: File, steam: SteamConnection, cancel: Cancel): Outcome {
        val steamId = steam.steamId ?: return Outcome(
            emptyList(),
            warning = "Steam didn't report an account ID, so achievements weren't synced.",
        )
        return flushQueue(
            queueFile = queueFile,
            fetch = {
                val cb = SteamConnection.await(steam.userStats.getUserStats(FACTORIO, steamId).toFuture())
                StatsSnapshot(cb.result, cb.crcStats, cb.schemaKeyValues, cb.achievementBlocks, cb.stats)
            },
            store = { crcStats, updates ->
                val cb = SteamConnection.await(
                    steam.userStatsWriter.storeUserStats(FACTORIO, steamId, crcStats, updates).toFuture()
                )
                StoreOutcome(cb.result, cb.statsOutOfDate, cb.failedValidation)
            },
            cancel = cancel,
        )
    }

    internal fun flushQueue(
        queueFile: File,
        fetch: () -> StatsSnapshot,
        store: (crcStats: Int, updates: List<Pair<Int, Int>>) -> StoreOutcome,
        cancel: Cancel,
        log: (warn: Boolean, message: String) -> Unit = { warn, msg -> if (warn) Log.w(TAG, msg) else Log.i(TAG, msg) },
    ): Outcome = synchronized(flushLock) {
        val pending = AchievementQueue.read(queueFile)
        if (pending.isEmpty) return Outcome(emptyList())

        cancel.check()
        var snapshot = fetch()
        if (snapshot.result != EResult.OK) {
            log(true, "getUserStats failed: ${snapshot.result}")
            return Outcome(emptyList(), warning = "Couldn't check Steam achievements (${snapshot.result}).")
        }

        var locations = achievementLocations(snapshot.schemaKeyValues)
        var statDefs = statDefinitions(snapshot.schemaKeyValues)
        if (locations.isEmpty()) {
            log(true, "Steam returned an empty achievement schema; preserving queue")
            return Outcome(emptyList(), warning = EMPTY_SCHEMA_WARNING)
        }

        val alreadyUnlocked = unlockedIds(locations, snapshot.achievementBlocks, snapshot.stats)
        val dropAchievements = ArrayList<String>()
        val remainingAchievements = ArrayList<String>()
        for (id in pending.achievements) {
            if (id !in locations) {
                log(true, "Achievement '$id' not found in Steam schema; removing from queue")
                dropAchievements += id
            } else if (id in alreadyUnlocked) {
                dropAchievements += id
            } else {
                remainingAchievements += id
            }
        }
        val dropStats = LinkedHashMap<String, Int>()
        val remainingStats = LinkedHashMap<String, Int>()
        for ((name, value) in pending.stats) {
            val def = statDefs[name]
            if (def == null || !def.isInt || !def.clientWritable) {
                log(true, "Stat '$name' not writable in Steam schema; removing from queue")
                dropStats[name] = value
            } else {
                remainingStats[name] = value
            }
        }
        if (dropAchievements.isNotEmpty() || dropStats.isNotEmpty()) {
            AchievementQueue.remove(queueFile, dropAchievements, dropStats)
        }
        if (remainingAchievements.isEmpty() && remainingStats.isEmpty()) return Outcome(emptyList())

        // Retry once if Steam says our stats CRC went stale between fetch and store.
        repeat(2) { attempt ->
            cancel.check()
            if (attempt > 0) {
                snapshot = fetch()
                if (snapshot.result != EResult.OK) {
                    log(true, "getUserStats retry failed: ${snapshot.result}")
                    return Outcome(emptyList(), warning = "Couldn't check Steam achievements (${snapshot.result}).")
                }
                locations = achievementLocations(snapshot.schemaKeyValues)
                statDefs = statDefinitions(snapshot.schemaKeyValues)
                if (locations.isEmpty()) {
                    log(true, "Steam returned an empty achievement schema on retry; preserving queue")
                    return Outcome(emptyList(), warning = EMPTY_SCHEMA_WARNING)
                }
            }

            val plan = plan(
                toUnlock = remainingAchievements,
                statInputs = remainingStats,
                locations = locations,
                statDefs = statDefs,
                blocks = snapshot.achievementBlocks,
                stats = snapshot.stats,
            )
            if (plan.updates.isEmpty()) {
                AchievementQueue.remove(queueFile, remainingAchievements, remainingStats.filterKeys { it in plan.completedStats })
                return Outcome(emptyList())
            }

            var response = store(snapshot.crcStats, plan.updates)
            var achievementsOnlyRetry = false
            if (response.result != EResult.OK &&
                !(response.statsOutOfDate && attempt == 0) &&
                plan.achievementUpdates.isNotEmpty() &&
                plan.statUpdates.isNotEmpty()
            ) {
                log(true, "Combined achievement/stat store failed (${response.result}); retrying achievements only")
                response = store(snapshot.crcStats, plan.achievementUpdates)
                achievementsOnlyRetry = true
            }

            when {
                response.result == EResult.OK -> {
                    val failedStats = response.failedValidation.toSet()
                    if (failedStats.isNotEmpty()) {
                        log(true, "storeUserStats failedValidation=$failedStats")
                    }
                    val removableAchievements = remainingAchievements.filter { id ->
                        val statId = locations[id]?.statId
                        statId == null || statId !in failedStats
                    }
                    val removableStats = if (achievementsOnlyRetry) {
                        emptyMap()
                    } else {
                        remainingStats.filter { (name, _) ->
                            val statId = statDefs[name]?.statId
                            // Remove rejected stats so they don't loop forever; keep maxChange-capped stats queued.
                            statId == null || statId in failedStats || name in plan.completedStats
                        }
                    }
                    AchievementQueue.remove(queueFile, removableAchievements, removableStats)
                    val confirmedIds = plan.unlocked.filter { id ->
                        val statId = locations[id]?.statId
                        statId != null && statId !in failedStats
                    }
                    val names = confirmedIds.map { id -> locations[id]?.displayName ?: id }
                    val failedAchievement = plan.unlocked.any { locations[it]?.statId in failedStats }
                    val failedStat = !achievementsOnlyRetry && remainingStats.keys.any { statDefs[it]?.statId in failedStats }
                    val warning = when {
                        failedAchievement -> "Some Steam achievements couldn't be validated and will be retried."
                        achievementsOnlyRetry -> "Unlocked achievements on Steam, but couldn't update achievement stats."
                        failedStat -> "Some Steam achievement stats couldn't be updated."
                        else -> null
                    }
                    return Outcome(names, warning)
                }
                response.statsOutOfDate && attempt == 0 -> {
                    log(false, "Steam reported stats out of date; retrying achievement unlock")
                }
                else -> {
                    log(true, "storeUserStats failed: ${response.result} (failedValidation=${response.failedValidation})")
                    val action = if (plan.achievementUpdates.isEmpty()) "update Steam achievement stats" else "unlock Steam achievements"
                    return Outcome(emptyList(), warning = "Couldn't $action (${response.result}).")
                }
            }
        }
        return Outcome(emptyList(), warning = "Couldn't unlock Steam achievements.")
    }

    internal fun achievementLocations(schemaKeyValues: KeyValue, language: String = "english"): Map<String, Location> {
        val statsNode = schemaKeyValues["stats"]
        if (statsNode == KeyValue.INVALID) return emptyMap()
        val result = HashMap<String, Location>()
        for (entry in statsNode.children) {
            val statId = entry.name?.toIntOrNull() ?: continue
            val bits = entry["bits"]
            if (statId < 0 || bits == KeyValue.INVALID) continue
            for (bitEntry in bits.children) {
                val bitIndex = bitEntry["bit"].asInteger(-1)
                val name = bitEntry["name"].value
                if (!name.isNullOrEmpty() && bitIndex in 0..31) {
                    val nameNode = bitEntry["display"]["name"]
                    val displayName = nameNode[language].value?.takeIf { it.isNotBlank() }
                        ?: nameNode.value?.takeIf { it.isNotBlank() }
                        ?: nameNode.children.firstOrNull { !it.value.isNullOrBlank() }?.value
                    val progress = parseProgressLink(bitEntry["progress"])
                    result[name] = Location(statId, bitIndex, displayName, progress)
                }
            }
        }
        return result
    }

    /**
     * Parses stat definitions (`type`, `min`, `max`, `maxchange`, `incrementonly`, `permission`) from the raw
     * `schemaKeyValues` blob. JavaSteam's `UserStatsCallback` only decodes the binary KV tree and keeps a local
     * `name -> statId` map inside `getExpandedAchievements`, without exposing stat schema metadata.
     */
    internal fun statDefinitions(schemaKeyValues: KeyValue): Map<String, StatDef> {
        val statsNode = schemaKeyValues["stats"]
        if (statsNode == KeyValue.INVALID) return emptyMap()
        val result = HashMap<String, StatDef>()
        for (entry in statsNode.children) {
            val statId = entry.name?.toIntOrNull() ?: continue
            if (statId < 0 || entry["bits"] != KeyValue.INVALID) continue
            val statName = entry["name"].value?.takeIf { it.isNotBlank() } ?: continue
            val rawType = entry["type"].value?.trim()?.lowercase(Locale.ROOT)
            val isInt = rawType == null || rawType.isEmpty() || rawType == "1" || rawType == "int"
            val incrementOnly = (parseSchemaInt(entry["incrementonly"].value) ?: 0) != 0
            val rawPerm = entry["permission"].value?.trim()
            val clientWritable = rawPerm.isNullOrEmpty() || parseSchemaInt(rawPerm) == 0
            result[statName] = StatDef(
                statId = statId,
                isInt = isInt,
                incrementOnly = incrementOnly,
                minValue = parseSchemaInt(entry["min"].value),
                maxValue = parseSchemaInt(entry["max"].value),
                maxChange = parseSchemaInt(entry["maxchange"].value),
                clientWritable = clientWritable,
            )
        }
        return result
    }

    internal fun unlockedIds(
        locations: Map<String, Location>,
        blocks: List<AchievementBlocks>,
        stats: List<Stats>,
    ): Set<String> {
        val masks = currentBlockMasks(locations, blocks, stats)
        val unlocked = HashSet<String>()
        for ((id, loc) in locations) {
            if (((masks[loc.statId] ?: 0) and (1 shl loc.bitIndex)) != 0) unlocked += id
        }
        return unlocked
    }

    internal fun plan(
        toUnlock: Collection<String>,
        schemaKeyValues: KeyValue,
        blocks: List<AchievementBlocks>,
        stats: List<Stats>,
        statInputs: Map<String, Int> = emptyMap(),
    ): Plan = plan(
        toUnlock = toUnlock,
        statInputs = statInputs,
        locations = achievementLocations(schemaKeyValues),
        statDefs = statDefinitions(schemaKeyValues),
        blocks = blocks,
        stats = stats,
    )

    internal fun plan(
        toUnlock: Collection<String>,
        statInputs: Map<String, Int> = emptyMap(),
        locations: Map<String, Location>,
        statDefs: Map<String, StatDef> = emptyMap(),
        blocks: List<AchievementBlocks>,
        stats: List<Stats>,
    ): Plan {
        val blockMasks = currentBlockMasks(locations, blocks, stats)
        val updatedMasks = LinkedHashMap<Int, Int>()
        val unlocked = ArrayList<String>()
        val missing = ArrayList<String>()
        val statValuesById = stats.associate { it.statId to it.statValue }
        val updatedStatValues = LinkedHashMap<Int, Int>()
        val appliedStats = LinkedHashMap<String, Int>()
        val completedStats = LinkedHashSet<String>()
        val missingStats = ArrayList<String>()

        fun applyStat(name: String, desiredRaw: Int, recordApplied: Boolean) {
            val def = statDefs[name]
            if (def == null || !def.isInt || !def.clientWritable) {
                if (recordApplied) missingStats += name
                return
            }
            val baseline = statValuesById[def.statId] ?: 0
            val current = updatedStatValues[def.statId] ?: baseline
            var candidate = desiredRaw
            def.minValue?.let { if (candidate < it) candidate = it }
            def.maxValue?.let { if (candidate > it) candidate = it }
            if (def.incrementOnly && candidate <= current) {
                if (recordApplied) {
                    appliedStats[name] = current
                    completedStats += name
                }
                return
            }
            if (candidate == current) {
                if (recordApplied) {
                    appliedStats[name] = candidate
                    completedStats += name
                }
                return
            }
            val delta = candidate.toLong() - baseline.toLong()
            val maxChange = def.maxChange?.takeIf { it > 0 }?.toLong()
            val capped = maxChange != null && kotlin.math.abs(delta) > maxChange
            if (capped) {
                if (!recordApplied) return
                candidate = if (delta > 0) (baseline.toLong() + maxChange).toInt() else (baseline.toLong() - maxChange).toInt()
            }
            updatedStatValues[def.statId] = candidate
            if (recordApplied) {
                appliedStats[name] = candidate
                if (!capped) completedStats += name
            }
        }

        // Apply explicit stat inputs before achievement progress links so an older lower stat never overwrites maxVal.
        for ((name, value) in statInputs) {
            applyStat(name, value, recordApplied = true)
        }

        for (id in toUnlock.distinct()) {
            val loc = locations[id]
            if (loc == null) {
                missing += id
                continue
            }
            val currentMask = updatedMasks[loc.statId] ?: blockMasks[loc.statId] ?: 0
            val bit = 1 shl loc.bitIndex
            if ((currentMask and bit) == 0) {
                updatedMasks[loc.statId] = currentMask or bit
                unlocked += id
                loc.progress?.let { link ->
                    val currentVal = updatedStatValues[statDefs[link.statName]?.statId]
                        ?: statDefs[link.statName]?.let { statValuesById[it.statId] }
                        ?: 0
                    if (link.maxVal > currentVal) applyStat(link.statName, link.maxVal, recordApplied = false)
                }
            }
        }

        val achievementUpdates = updatedMasks.entries.map { (statId, mask) -> statId to mask }
        val statUpdates = updatedStatValues.entries.map { (statId, value) -> statId to value }
        return Plan(achievementUpdates, statUpdates, unlocked, appliedStats, completedStats, missing, missingStats)
    }

    private fun parseProgressLink(progressNode: KeyValue): ProgressLink? {
        if (progressNode == KeyValue.INVALID) return null
        val operand = progressNode["value"]["operand1"].value?.takeIf { it.isNotBlank() } ?: return null
        val maxVal = parseSchemaInt(progressNode["max_val"].value) ?: return null
        return ProgressLink(operand, maxVal)
    }

    private fun parseSchemaInt(raw: String?): Int? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return trimmed.toIntOrNull() ?: trimmed.toDoubleOrNull()?.takeIf {
            it.isFinite() && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE && it % 1.0 == 0.0
        }?.toInt()
    }

    private fun currentBlockMasks(
        locations: Map<String, Location>,
        blocks: List<AchievementBlocks>,
        stats: List<Stats>,
    ): HashMap<Int, Int> {
        val achievementStatIds = locations.values.mapTo(HashSet()) { it.statId }
        val blockMasks = HashMap<Int, Int>()
        for (block in blocks) {
            var mask = 0
            for (i in 0 until minOf(block.unlockTime.size, 32)) {
                if (block.unlockTime[i] != 0) mask = mask or (1 shl i)
            }
            blockMasks[block.achievementId] = (blockMasks[block.achievementId] ?: 0) or mask
        }
        for (stat in stats) {
            if (stat.statId in achievementStatIds) {
                blockMasks[stat.statId] = (blockMasks[stat.statId] ?: 0) or stat.statValue
            }
        }
        return blockMasks
    }

    private const val EMPTY_SCHEMA_WARNING = "Couldn't read Steam's achievement list, so achievements weren't synced."
    private const val TAG = "SteamAchievements"
}
