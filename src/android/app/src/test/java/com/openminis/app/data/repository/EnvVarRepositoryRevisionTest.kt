package com.openminis.app.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [W2-14] The change counter the sandbox uses to skip re-reading (and
 * re-decrypting) the environment on every shell call.
 *
 * Robolectric's application has no AndroidKeyStore and P-06 makes the
 * production factory fail closed there; this test injects a plain
 * SharedPreferences backend through the internal constructor because the
 * revision contract is independent of the storage backend. The fail-closed
 * production path is covered by EncryptedPrefsFactoryTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class EnvVarRepositoryRevisionTest {

    private fun repository(context: Context): EnvVarRepository {
        val prefs = context.getSharedPreferences("env_var_revision_test", Context.MODE_PRIVATE)
        return EnvVarRepository(context) { _, _ -> prefs }
    }

    @Test
    fun `every mutation bumps the revision`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = repository(context)
        val start = repo.revision

        assertTrue(repo.add("OPENMINIS_REVISION_TEST", "v1"))
        assertEquals(start + 1, repo.revision)
        assertEquals("v1", repo.allAsDict()["OPENMINIS_REVISION_TEST"])

        val id = repo.entries.value.first { it.key == "OPENMINIS_REVISION_TEST" }.id
        assertTrue(repo.update(id, "OPENMINIS_REVISION_TEST", "v2"))
        assertEquals(start + 2, repo.revision)
        assertEquals("v2", repo.allAsDict()["OPENMINIS_REVISION_TEST"])

        repo.delete(id)
        assertEquals(start + 3, repo.revision)
        assertTrue(repo.allAsDict().isEmpty())
    }

    @Test
    fun `a rejected mutation leaves the revision alone`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = repository(context)
        val start = repo.revision
        // lower-case is normalized, but a leading digit is invalid
        assertTrue(!repo.add("1BAD", "x"))
        assertEquals(start, repo.revision)
        assertTrue(!repo.update("missing-id", "LEGAL", "x"))
        assertEquals(start, repo.revision)
    }
}
