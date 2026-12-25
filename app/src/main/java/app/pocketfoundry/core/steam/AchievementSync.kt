package app.pocketfoundry.core.steam

import android.util.Log
import app.pocketfoundry.core.steam.CloudSaves.FACTORIO
import app.pocketfoundry.core.system.Cancel
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.AchievementBlocks
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.Stats
import `in`.dragonbra.javasteam.types.KeyValue
import java.io.File

/** Unlocks queued Factorio achievement IDs on Steam via JavaSteam's user stats messages. */
object AchievementSync {
    internal data class Location(val statId: Int, val bitIndex: Int, val displayName: String?)

    internal class Plan(
        val updates: List<Pair<Int, Int>>,
        val unlocked: List<String>,
        val missingFromSchema: List<String>,
    )

    class Outcome(val unlocked: List<String>, val warning: String? = null)

    /** Serializes live unlock flushes against CloudSync so two ClientStoreUserStats2 writes never overlap. */
    internal val flushLock = Any()

    fun flushQueue(queueFile: File, steam: SteamConnection, cancel: Cancel): Outcome = synchronized(flushLock) {
        val queued = AchievementQueue.read(queueFile)
        if (queued.isEmpty()) return Outcome(emptyList())

        val steamId = steam.steamId ?: return Outcome(
            emptyList(),
            warning = "Steam didn't report an account ID, so achievements weren't synced.",
        )

        cancel.check()
        var snapshot = SteamConnection.await(steam.userStats.getUserStats(FACTORIO, steamId).toFuture())
        if (snapshot.result != EResult.OK) {
            Log.w(TAG, "getUserStats failed: ${snapshot.result}")
            return Outcome(emptyList(), warning = "Couldn't check Steam achievements (${snapshot.result}).")
        }

        var locations = achievementLocations(snapshot.schemaKeyValues)
        if (locations.isEmpty()) {
            Log.w(TAG, "Steam returned an empty achievement schema; preserving queue")
            return Outcome(emptyList(), warning = EMPTY_SCHEMA_WARNING)
        }

        val alreadyUnlocked = unlockedIds(locations, snapshot.achievementBlocks, snapshot.stats)
        val toDrop = ArrayList<String>()
        val remaining = ArrayList<String>()
        for (id in queued) {
            if (id !in locations) {
                Log.w(TAG, "Achievement '$id' not found in Steam schema; removing from queue")
                toDrop += id
            } else if (id in alreadyUnlocked) {
                toDrop += id
            } else {
                remaining += id
            }
        }
        if (toDrop.isNotEmpty()) AchievementQueue.remove(queueFile, toDrop)
        if (remaining.isEmpty()) return Outcome(emptyList())

        // Retry once if Steam says our stats CRC went stale between fetch and store.
        repeat(2) { attempt ->
            cancel.check()
            if (attempt > 0) {
                snapshot = SteamConnection.await(steam.userStats.getUserStats(FACTORIO, steamId).toFuture())
                if (snapshot.result != EResult.OK) {
                    Log.w(TAG, "getUserStats retry failed: ${snapshot.result}")
                    return Outcome(emptyList(), warning = "Couldn't check Steam achievements (${snapshot.result}).")
                }
                locations = achievementLocations(snapshot.schemaKeyValues)
                if (locations.isEmpty()) {
                    Log.w(TAG, "Steam returned an empty achievement schema on retry; preserving queue")
                    return Outcome(emptyList(), warning = EMPTY_SCHEMA_WARNING)
                }
            }

            val plan = plan(remaining, snapshot.schemaKeyValues, snapshot.achievementBlocks, snapshot.stats)
            if (plan.updates.isEmpty()) {
                AchievementQueue.remove(queueFile, remaining)
                return Outcome(emptyList())
            }

            val response = SteamConnection.await(
                steam.userStatsWriter.storeUserStats(FACTORIO, steamId, snapshot.crcStats, plan.updates).toFuture()
            )
            when {
                response.result == EResult.OK -> {
                    AchievementQueue.remove(queueFile, plan.unlocked)
                    val names = plan.unlocked.map { id -> locations[id]?.displayName ?: id }
                    return Outcome(names)
                }
                response.statsOutOfDate && attempt == 0 -> {
                    Log.i(TAG, "Steam reported stats out of date; retrying achievement unlock")
                }
                else -> {
                    Log.w(TAG, "storeUserStats failed: ${response.result} (failedValidation=${response.failedValidation})")
                    return Outcome(emptyList(), warning = "Couldn't unlock Steam achievements (${response.result}).")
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
            if (statId <= 0 || bits == KeyValue.INVALID) continue
            for (bitEntry in bits.children) {
                val bitIndex = bitEntry["bit"].asInteger(-1)
                val name = bitEntry["name"].value
                if (!name.isNullOrEmpty() && bitIndex in 0..31) {
                    val displayName = bitEntry["display"]["name"][language].value?.takeIf { it.isNotBlank() }
                    result[name] = Location(statId, bitIndex, displayName)
                }
            }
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
    ): Plan {
        val locations = achievementLocations(schemaKeyValues)
        val blockMasks = currentBlockMasks(locations, blocks, stats)
        val updatedMasks = LinkedHashMap<Int, Int>()
        val unlocked = ArrayList<String>()
        val missing = ArrayList<String>()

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
            }
        }

        val updates = updatedMasks.entries.map { (statId, mask) -> statId to mask }
        return Plan(updates, unlocked, missing)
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
            blockMasks[block.achievementId] = mask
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
