package app.pocketfoundry.core.runtime

/**
 * Strongly typed process environment separating `LD_PRELOAD` entries from scalar environment variables,
 * serialized to a flat `Map<String, String>` only when launching a process.
 */
class ProcessEnvironment(
    variables: Map<String, String> = emptyMap(),
    preloads: List<String> = emptyList(),
) {
    val variables: Map<String, String> = LinkedHashMap(variables)
    val preloads: List<String> = preloads.map(String::trim).filter(String::isNotEmpty).distinct()

    init {
        require(LD_PRELOAD !in this.variables) { "Pass LD_PRELOAD entries via preloads" }
    }

    operator fun get(name: String): String? = variables[name]

    operator fun contains(name: String): Boolean = name in variables

    fun isEmpty(): Boolean = variables.isEmpty() && preloads.isEmpty()

    fun merge(other: ProcessEnvironment): ProcessEnvironment {
        val mergedVars = LinkedHashMap<String, String>(variables.size + other.variables.size)
        mergedVars.putAll(variables)
        mergedVars.putAll(other.variables)
        val mergedPreloads = LinkedHashSet<String>(preloads.size + other.preloads.size)
        mergedPreloads.addAll(preloads)
        mergedPreloads.addAll(other.preloads)
        return ProcessEnvironment(mergedVars, mergedPreloads.toList())
    }

    operator fun plus(other: ProcessEnvironment): ProcessEnvironment = merge(other)

    operator fun plus(entry: Pair<String, String>): ProcessEnvironment = merge(ProcessEnvironment(variables = mapOf(entry)))

    operator fun plus(entries: Map<String, String>): ProcessEnvironment =
        if (entries.isEmpty()) this else merge(ProcessEnvironment(variables = entries))

    fun toMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>(variables.size + if (preloads.isNotEmpty()) 1 else 0)
        out.putAll(variables)
        if (preloads.isNotEmpty()) out[LD_PRELOAD] = preloads.joinToString(":")
        return out
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is ProcessEnvironment && variables == other.variables && preloads == other.preloads)

    override fun hashCode(): Int = 31 * variables.hashCode() + preloads.hashCode()

    override fun toString(): String = "ProcessEnvironment(variables=$variables, preloads=$preloads)"

    companion object {
        const val LD_PRELOAD = "LD_PRELOAD"
        val EMPTY = ProcessEnvironment()

        internal fun splitPreloadValue(value: String): List<String> =
            value.split(':', ' ', '\t').map(String::trim).filter(String::isNotEmpty)
    }
}
