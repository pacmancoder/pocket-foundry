package app.pocketfoundry.core.game

import app.pocketfoundry.core.drivers.Route
import app.pocketfoundry.core.runtime.ProcessEnvironment
import app.pocketfoundry.core.system.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class GameEnvironmentTest {
    private val paths = Paths(File("/files"), File("/lib"))
    private val layer = paths.glLayer.path
    private val mobileGlues = ProcessEnvironment(
        variables = mapOf("SDL_OPENGL_LIBRARY" to "/d/libmobileglues.so", "SDL_EGL_LIBRARY" to "/d/libmgx11.so",
                          "SDL_VIDEO_FORCE_EGL" to "1")
    )

    @Test fun `in front of Mesa the layer loads the runtime's OpenGL and EGL and counts the GPU memory`() {
        val over = GameEnvironment.layer(
            ProcessEnvironment(variables = mapOf("MESA_LOADER_DRIVER_OVERRIDE" to "zink")),
            paths,
            Route.PHONE,
            low = false,
        )
        assertEquals(layer, over["SDL_OPENGL_LIBRARY"])
        assertEquals(layer, over["SDL_EGL_LIBRARY"])
        assertEquals("libGL.so.1", over[GameEnvironment.LOW_GL])
        assertEquals("libEGL.so.1", over[GameEnvironment.LOW_EGL])
        assertEquals(paths.gpuMemory.path, over[GameEnvironment.GPU_MEMORY])
        assertNull(over[GameEnvironment.LOW_HALF])
        assertEquals("zink", over["MESA_LOADER_DRIVER_OVERRIDE"])
    }

    @Test fun `in front of MobileGlues the layer loads the libraries SDL was given`() {
        val over = GameEnvironment.layer(mobileGlues, paths, Route.MOBILEGLUES, low = false)
        assertEquals("/d/libmobileglues.so", over[GameEnvironment.LOW_GL])
        assertEquals("/d/libmgx11.so", over[GameEnvironment.LOW_EGL])
        assertEquals(layer, over["SDL_OPENGL_LIBRARY"])
        assertEquals(layer, over["SDL_EGL_LIBRARY"])
        assertEquals("1", over["SDL_VIDEO_FORCE_EGL"])
        assertEquals(paths.gpuMemory.path, over[GameEnvironment.GPU_MEMORY])
    }

    @Test fun `ASTC gives the layer a folder for its blocks`() {
        val over = GameEnvironment.layer(mobileGlues, paths, Route.MOBILEGLUES, low = false, astc = true)
        assertEquals("/cache/astc", over[GameEnvironment.LOW_ASTC])
        assertEquals("/files/factorio/atlas-cache.dat.astc", over[GameEnvironment.LOW_ASTC_PINS])
        assertEquals(layer, over["SDL_OPENGL_LIBRARY"])
        assertNull(GameEnvironment.layer(mobileGlues, paths, Route.MOBILEGLUES, low = false)[GameEnvironment.LOW_ASTC])
    }

    @Test fun `Low sprites turn the layer's halving on`() {
        for (route in listOf(Route.MESA_VULKAN, Route.MOBILEGLUES)) {
            val over = GameEnvironment.layer(mobileGlues, paths, route, low = true)
            assertEquals("1", over[GameEnvironment.LOW_HALF])
            assertEquals(paths.gpuMemory.path, over[GameEnvironment.GPU_MEMORY])
        }
    }

    @Test fun `on the CPU the layer stays out unless Low sprites need it, and counts nothing`() {
        val environment = ProcessEnvironment(variables = mapOf("GALLIUM_DRIVER" to "llvmpipe"))
        assertEquals(environment, GameEnvironment.layer(environment, paths, Route.CPU, low = false))
        val low = GameEnvironment.layer(environment, paths, Route.CPU, low = true)
        assertEquals(layer, low["SDL_OPENGL_LIBRARY"])
        assertEquals("1", low[GameEnvironment.LOW_HALF])
        assertNull(low[GameEnvironment.GPU_MEMORY])
    }

    @Test fun `mergeEnvironment combines typed environments and LD_PRELOAD entries without overwriting or duplicating them`() {
        val base = ProcessEnvironment(variables = mapOf("FOO" to "bar"), preloads = listOf("/a.so", "/b.so", "/c.so"))
        val merged = GameEnvironment.mergeEnvironment(
            base,
            ProcessEnvironment(variables = mapOf("COLD" to "1"), preloads = listOf("/b.so", "/d.so")),
            ProcessEnvironment(
                variables = mapOf("STEAM" to paths.steamSocket.path),
                preloads = listOf(paths.steamAchievements.path),
            ),
            ProcessEnvironment.EMPTY,
        ).toMap()
        assertEquals("/a.so:/b.so:/c.so:/d.so:${paths.steamAchievements.path}", merged["LD_PRELOAD"])
        assertEquals("bar", merged["FOO"])
        assertEquals("1", merged["COLD"])
        assertEquals(paths.steamSocket.path, merged["STEAM"])
        assertNull(
            GameEnvironment.mergeEnvironment(
                ProcessEnvironment(variables = mapOf("FOO" to "bar")),
                ProcessEnvironment(preloads = listOf(" ", "\t")),
            ).toMap()["LD_PRELOAD"]
        )
    }

    @Test fun `mergeEnvironment overrides later scalar variables and rejects direct LD_PRELOAD variable`() {
        val merged = GameEnvironment.mergeEnvironment(
            ProcessEnvironment(variables = mapOf("FOO" to "one", "KEEP" to "yes")),
            ProcessEnvironment(variables = mapOf("FOO" to "two")),
        )
        assertEquals("two", merged["FOO"])
        assertEquals("yes", merged["KEEP"])

        val normalized = ProcessEnvironment(preloads = listOf(" ", "\t"))
        assertEquals(ProcessEnvironment.EMPTY, normalized)
        assertEquals(true, normalized.isEmpty())
        assertEquals(ProcessEnvironment(preloads = listOf("/a.so")), ProcessEnvironment(preloads = listOf(" /a.so ", "/a.so")))

        val failed = runCatching {
            ProcessEnvironment(variables = mapOf(ProcessEnvironment.LD_PRELOAD to "/a.so"))
        }
        assertEquals(IllegalArgumentException::class.java, failed.exceptionOrNull()?.javaClass)
    }
}
