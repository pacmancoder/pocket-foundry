package app.pocketfoundry.core.steam

import java.io.File

/** Durable, atomic line-based queue of Factorio achievement IDs waiting to be unlocked on Steam. */
object AchievementQueue {
    private val lock = Any()

    fun read(queue: File): List<String> = synchronized(lock) {
        readLocked(queue)
    }

    fun enqueue(queue: File, id: String): Boolean = enqueue(queue, listOf(id))

    /** Adds [ids] not already queued; returns true when the queue changed. */
    fun enqueue(queue: File, ids: Collection<String>): Boolean = synchronized(lock) {
        val current = LinkedHashSet(readLocked(queue))
        val before = current.size
        for (id in ids) {
            val trimmed = id.trim()
            if (trimmed.isNotEmpty()) current += trimmed
        }
        if (current.size == before) return@synchronized false
        writeLocked(queue, current.toList())
        true
    }

    fun remove(queue: File, ids: Collection<String>) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            val drop = ids.toSet()
            val remaining = readLocked(queue).filterNot { it in drop }
            writeLocked(queue, remaining)
        }
    }

    fun clear(queue: File) = synchronized(lock) {
        queue.delete()
    }

    private fun readLocked(queue: File): List<String> {
        if (!queue.exists()) return emptyList()
        return runCatching {
            queue.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(queue: File, ids: List<String>) {
        if (ids.isEmpty()) {
            queue.delete()
            return
        }
        val bytes = ids.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        queue.parentFile?.mkdirs()
        val part = File(queue.path + ".part")
        part.writeBytes(bytes)
        if (!part.renameTo(queue)) {
            try {
                queue.writeBytes(bytes)
            } finally {
                part.delete()
            }
        }
    }
}
