package app.pocketfoundry.core.steam

import java.io.File
import java.io.FileOutputStream

/**
 * Durable, atomic UTF-8 line-based queue of Factorio achievements and integer stats waiting to be sent to Steam.
 *
 * File format (LF-separated UTF-8, blank lines ignored, written atomically via `<path>.part`):
 * - Achievement unlock line: `<achievement-id>`
 * - Stat update line: `stat:<stat-name>=<signed-int32>`
 *
 * Example:
 * ```
 * getting-on-track
 * lazy-bastard
 * stat:electronic-circuits-production-overall=10000
 * ```
 *
 * Factorio achievement and stat identifiers match `[A-Za-z0-9_.-]{1,128}`, so the `stat:` prefix and `=` delimiter
 * cannot collide with achievement IDs.
 */
object AchievementQueue {
    data class Pending(
        val achievements: List<String> = emptyList(),
        val stats: Map<String, Int> = emptyMap(),
    ) {
        val isEmpty get() = achievements.isEmpty() && stats.isEmpty()
    }

    private const val STAT_PREFIX = "stat:"
    private val lock = Any()

    fun read(queue: File): Pending = synchronized(lock) {
        readLockedOrNull(queue) ?: Pending()
    }

    fun enqueue(queue: File, id: String): Boolean = enqueue(queue, listOf(id))

    /** Adds achievement [ids] not already queued; returns true when the queue changed. */
    fun enqueue(queue: File, ids: Collection<String>): Boolean = synchronized(lock) {
        val current = readLockedOrNull(queue) ?: return@synchronized false
        val achievements = LinkedHashSet(current.achievements)
        val before = achievements.size
        for (id in ids) {
            val trimmed = id.trim()
            if (isValidToken(trimmed)) achievements += trimmed
        }
        if (achievements.size == before) return@synchronized false
        writeLocked(queue, Pending(achievements.toList(), current.stats))
        true
    }

    /** Queues the latest integer [value] for stat [name]; returns true when the queued value changed. */
    fun enqueueStat(queue: File, name: String, value: Int): Boolean = synchronized(lock) {
        val trimmed = name.trim()
        if (!isValidToken(trimmed)) return@synchronized false
        val current = readLockedOrNull(queue) ?: return@synchronized false
        if (current.stats[trimmed] == value) return@synchronized false
        val stats = LinkedHashMap(current.stats)
        stats[trimmed] = value
        writeLocked(queue, Pending(current.achievements, stats))
        true
    }

    /**
     * Removes matching [achievements], and removes each entry in [stats] only if its queued value still equals the
     * snapshot value so newer concurrent stat updates are preserved.
     */
    fun remove(queue: File, achievements: Collection<String>, stats: Map<String, Int> = emptyMap()) {
        if (achievements.isEmpty() && stats.isEmpty()) return
        synchronized(lock) {
            val current = readLockedOrNull(queue) ?: return@synchronized
            val dropAchievements = achievements.toSet()
            val remainingAchievements = current.achievements.filterNot { it in dropAchievements }
            val remainingStats = LinkedHashMap<String, Int>(current.stats.size)
            for ((name, value) in current.stats) {
                if (stats[name] != value) remainingStats[name] = value
            }
            if (remainingAchievements.size == current.achievements.size && remainingStats.size == current.stats.size) {
                return@synchronized
            }
            writeLocked(queue, Pending(remainingAchievements, remainingStats))
        }
    }

    fun clear(queue: File) = synchronized(lock) {
        queue.delete()
        partFile(queue).delete()
    }

    private fun isValidToken(value: String): Boolean =
        value.isNotEmpty() && !value.startsWith(STAT_PREFIX) && value.none { it == '=' || it <= ' ' }

    private fun partFile(queue: File) = File(queue.path + ".part")

    private fun readLockedOrNull(queue: File): Pending? {
        if (!queue.exists()) return Pending()
        return runCatching {
            val achievements = LinkedHashSet<String>()
            val stats = LinkedHashMap<String, Int>()
            for (rawLine in queue.readLines(Charsets.UTF_8)) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith(STAT_PREFIX)) {
                    val rest = line.removePrefix(STAT_PREFIX)
                    val eq = rest.indexOf('=')
                    if (eq <= 0) continue
                    val name = rest.substring(0, eq).trim()
                    val value = rest.substring(eq + 1).trim().toIntOrNull() ?: continue
                    if (isValidToken(name)) stats[name] = value
                } else if (isValidToken(line)) {
                    achievements += line
                }
            }
            Pending(achievements.toList(), stats)
        }.getOrNull()
    }

    private fun writeLocked(queue: File, pending: Pending) {
        if (pending.isEmpty) {
            queue.delete()
            partFile(queue).delete()
            return
        }
        val lines = ArrayList<String>(pending.achievements.size + pending.stats.size)
        lines.addAll(pending.achievements)
        for ((name, value) in pending.stats) {
            lines.add("$STAT_PREFIX$name=$value")
        }
        val bytes = lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        queue.parentFile?.mkdirs()
        val part = partFile(queue)
        try {
            FileOutputStream(part).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
        if (!part.renameTo(queue)) {
            try {
                FileOutputStream(queue).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
            } finally {
                part.delete()
            }
        }
    }
}
