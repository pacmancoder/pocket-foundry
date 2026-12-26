package app.pocketfoundry.core.game

import android.content.Context
import app.pocketfoundry.core.drivers.Drivers
import app.pocketfoundry.core.drivers.Route
import app.pocketfoundry.core.runtime.ProcessEnvironment
import app.pocketfoundry.core.system.Paths
import app.pocketfoundry.core.system.Settings

internal object GameEnvironment {
    internal const val DETAILED_LOGS = "POCKETFOUNDRY_DETAILED_LOGS"
    internal const val LOW_GL = "POCKETFOUNDRY_LOW_GL"
    internal const val LOW_EGL = "POCKETFOUNDRY_LOW_EGL"
    internal const val LOW_HALF = "POCKETFOUNDRY_LOW_HALF"
    internal const val GPU_MEMORY = "POCKETFOUNDRY_GPU_MEMORY"
    internal const val LOW_ASTC = "POCKETFOUNDRY_LOW_ASTC"
    internal const val LOW_ASTC_PINS = "POCKETFOUNDRY_LOW_ASTC_PINS"
    private const val SDL_GL = "SDL_OPENGL_LIBRARY"
    private const val SDL_EGL = "SDL_EGL_LIBRARY"

    /**
     * glibc keeps the blocks the game frees for later. Giving back those of 1 MB and more, loading the sprites peaked
     * 18% lower on a vivo X200 Ultra (1.69 GB -> 1.39), and the game held 23% less once loaded.
     */
    private val MEMORY = ProcessEnvironment(
        variables = mapOf("GLIBC_TUNABLES" to
                              "glibc.malloc.mmap_threshold=1048576:glibc.malloc.trim_threshold=1048576")
    )

    fun of(context: Context, driver: String): ProcessEnvironment =
        Drivers.environment(context, driver) + MEMORY + detailedLogs(context) + Drivers.overrides(context, driver)

    fun detailedLogs(context: Context): ProcessEnvironment =
        if (Settings(context).detailedLogs) ProcessEnvironment(variables = mapOf(DETAILED_LOGS to "1", "MESA_DEBUG" to "1"))
        else ProcessEnvironment.EMPTY

    /**
     * The layer stands in front of the OpenGL and EGL SDL would load, and loads them itself. Android tells an app nothing
     * of another process's GPU memory, so the layer counts the game's; with Low sprites it also keeps the atlases at
     * half. llvmpipe's textures are the game's own memory, which Android already counts, so on the CPU it stays out
     * unless Low needs it. The ASTC it makes for a GPU without BC is kept for the next start: making it took 24 s on a
     * vivo X200 Ultra.
     */
    fun layer(environment: ProcessEnvironment, paths: Paths, route: Route, low: Boolean, astc: Boolean = false):
            ProcessEnvironment {
        val counted = route != Route.CPU
        if (!counted && !low) return environment
        val extra = LinkedHashMap<String, String>().apply {
            put(LOW_GL, environment[SDL_GL] ?: "libGL.so.1")
            put(LOW_EGL, environment[SDL_EGL] ?: "libEGL.so.1")
            put(SDL_GL, paths.glLayer.path)
            put(SDL_EGL, paths.glLayer.path)
            if (low) put(LOW_HALF, "1")
            if (counted) put(GPU_MEMORY, paths.gpuMemory.path)
            if (astc) {
                put(LOW_ASTC, paths.astcCache.path)
                put(LOW_ASTC_PINS, paths.atlasCacheNames.path)
            }
        }
        return environment + extra
    }

    /** Merges typed environments while keeping distinct `LD_PRELOAD` entries ordered. */
    internal fun mergeEnvironment(
        base: ProcessEnvironment,
        vararg extras: ProcessEnvironment,
    ): ProcessEnvironment = extras.fold(base) { acc, extra -> acc.merge(extra) }
}
