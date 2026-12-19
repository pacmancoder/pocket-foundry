package app.pocketfoundry.core.steam

import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.AchievementBlocks
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.Stats
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.SteamUserStats
import java.io.File
import java.io.IOException

/** Copies completed vanilla Factorio achievements into the logged-in Steam account. */
class SteamAchievements(private val steam: SteamConnection) {
    data class Result(val unlocked: List<String>)

    fun sync(appId: Int, achievementsFile: File): Result {
        val handler = steam.userStats
        val steamId = steam.steamId ?: throw IOException("Steam did not provide the account ID")
        val callback = SteamConnection.await(handler.getUserStats(appId, steamId))
        if (callback.result != EResult.OK) throw SteamRefused(callback.result)

        val local = AchievementsDat.read(achievementsFile).associateBy { it.name }
        val expanded = callback.getExpandedAchievements("english")
        val byName = expanded.mapNotNull { it.name?.let { name -> name to it } }.toMap()
        val updated = callback.stats.associate { it.statId to it.statValue }.toMutableMap()
        val unlocked = ArrayList<String>()

        for ((name, record) in local) {
            val achievement = byName[name] ?: continue
            if (achievement.isUnlocked || !earned(record, achievement)) continue
            val block = achievement.achievementId / 100
            val bit = achievement.achievementId % 100
            if (bit !in 0..31) continue
            val current = updated[block] ?: continue
            updated[block] = current.toUInt().toLong().or(1L shl bit).toInt()
            unlocked += name
        }
        if (unlocked.isEmpty()) return Result(emptyList())

        val stats = updated.map { (id, value) -> Stats(id, value) }
        val stored = SteamConnection.await(handler.storeUserStats(appId, callback.crcStats, stats))
        if (stored.result != EResult.OK) throw SteamRefused(stored.result)
        return Result(unlocked)
    }

    private fun earned(record: AchievementsDat.Record, steam: AchievementBlocks): Boolean = when {
        record.type in RECORD_TYPES -> true
        record.type == "change-surface-achievement" -> record.payload.firstOrNull()?.toInt() == 1
        steam.hasProgress -> (AchievementsDat.counter(record) ?: return false) >= steam.progressMax!!.toDouble()
        else -> false
    }

    private companion object {
        val RECORD_TYPES = setOf("achievement", "complete-objective-achievement", "research-achievement")
    }
}
