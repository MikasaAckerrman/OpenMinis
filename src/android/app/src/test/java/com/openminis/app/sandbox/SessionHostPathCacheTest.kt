package com.openminis.app.sandbox

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * [W2-15] The cached canonical session base must not change what
 * resolveSessionHostPath answers — only how often it pays the realpath call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SessionHostPathCacheTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `an in-session file resolves to its canonical host path`() {
        val base = File(context.filesDir, "minis-sessions/s1/workspace").apply { mkdirs() }
        val host = File(base, "a.txt").apply { writeText("x") }
        val resolved = PRootKernel.resolveSessionHostPath(
            "s1", "/var/minis/workspace/a.txt", context,
        )
        assertEquals(host.canonicalPath, resolved?.path)
    }

    @Test
    fun `a path outside the session base is refused even after the base is cached`() {
        File(context.filesDir, "minis-sessions/s1/workspace").mkdirs()
        File(context.filesDir, "minis-sessions/s2/workspace").mkdirs()
        // First call caches s1's canonical base.
        assertEquals(
            File(context.filesDir, "minis-sessions/s1/workspace/a.txt").canonicalPath,
            PRootKernel.resolveSessionHostPath("s1", "/var/minis/workspace/a.txt", context)?.path,
        )
        // Traversal through the same (now cached) base is still rejected.
        assertNull(
            PRootKernel.resolveSessionHostPath(
                "s1",
                "/var/minis/workspace/../../minis-sessions/s2/workspace/x",
                context,
            ),
        )
    }

    @Test
    fun `a file created after the base was cached still resolves`() {
        val base = File(context.filesDir, "minis-sessions/s1/workspace").apply { mkdirs() }
        PRootKernel.resolveSessionHostPath("s1", "/var/minis/workspace/late.txt", context)
        val late = File(base, "late.txt").apply { writeText("now") }
        assertEquals(
            late.canonicalPath,
            PRootKernel.resolveSessionHostPath("s1", "/var/minis/workspace/late.txt", context)?.path,
        )
    }

    @Test
    fun `the session root itself resolves to the canonical base`() {
        val base = File(context.filesDir, "minis-sessions/s1/workspace").apply { mkdirs() }
        assertEquals(
            base.canonicalPath,
            PRootKernel.resolveSessionHostPath("s1", "/var/minis/workspace", context)?.path,
        )
    }
}
