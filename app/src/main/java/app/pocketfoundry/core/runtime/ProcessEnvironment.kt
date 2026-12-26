package app.pocketfoundry.core.runtime

/**
 * Strongly typed process environment separating `LD_PRELOAD` entries from scalar environment variables,
 * serialized to a flat `Map<String, String>` only when launching a process.
 */
data class ProcessEnvironment(
    val variables: Map<String, String> = emptyMap(),
    val preloads: List<String> = emptyList(),
) {
    init {
        require(LD_PRELOAD !in variables) { "Pass LD_PRELOAD entries via preloads or ProcessEnvironment.fromMap" }
    }

    fun merge(other: ProcessEnvironment): ProcessEnvironment {
        val mergedVars = LinkedHashMap<String, String>(variables.size + other.variables.size)
        mergedVars.putAll(variables)
        mergedVars.putAll(other.variables)
        val mergedPreloads = LinkedHashSet<String>(preloads.size + other.preloads.size)
        preloads.forEach { entry -> entry.trim().takeIf { it.isNotEmpty() }?.let(mergedPreloads::add) }
        other.preloads.forEach { entry -> entry.trim().takeIf { it.isNotEmpty() }?.let(mergedPreloads::add) }
        return ProcessEnvironment(mergedVars, mergedPreloads.toList())
    }

    fun toMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>(variables.size + 1)
        out.putAll(variables)
        val distinct = preloads.map(String::trim).filter(String::isNotEmpty).distinct()
        if (distinct.isNotEmpty()) out[LD_PRELOAD] = distinct.joinToString(":")
        else out.remove(LD_PRELOAD)
        return out
    }

    companion object {
        const val LD_PRELOAD = "LD_PRELOAD"
        val EMPTY = ProcessEnvironment()

        fun fromMap(map: Map<String, String>): ProcessEnvironment {
            if (map.isEmpty()) return EMPTY
            val vars = LinkedHashMap<String, String>(map.size)
            val preloads = LinkedHashSet<String>()
            for ((key, value) in map) {
                if (key == LD_PRELOAD) {
                    value.split(':', ' ', '\t').map(String::trim).filter(String::isNotEmpty).let(preloads::addAll)
                } else {
                    vars[key] = value
                }
            }
            return ProcessEnvironment(vars, preloads.toList())
        }
    }
}
