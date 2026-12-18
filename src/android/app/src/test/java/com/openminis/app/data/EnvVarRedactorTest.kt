package com.openminis.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.repository.EnvVarRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-16] Privacy Mode: redaction happens before shell preview/artifact and
 * the later ChatViewModel pass must not duplicate or mangle SYSTEM_REMINDER.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class EnvVarRedactorTest {

    private lateinit var context: Context
    private lateinit var repo: EnvVarRepository
    private var previousRepo: EnvVarRepository? = null
    private var previousEnabled: Boolean = true
    private val secret = "sk-redactor-test-SECRET-0123456789"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences("env_var_redactor_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        repo = EnvVarRepository(context) { _, _ -> prefs }
        assertTrue(repo.add("REDACTOR_TEST_SECRET", secret))
        previousRepo = EnvVarRedactor.envVarRepository
        previousEnabled = EnvVarPrivacyStore.enabled.value
        EnvVarRedactor.envVarRepository = repo
        EnvVarPrivacyStore.setEnabled(true)
    }

    @After
    fun tearDown() {
        EnvVarRedactor.envVarRepository = previousRepo
        EnvVarPrivacyStore.setEnabled(previousEnabled)
    }

    @Test
    fun `enabled redaction masks values and appends the reminder once`() {
        val masked = EnvVarRedactor.mask(secret)
        val (out, hits) = EnvVarRedactor.redactIfEnabled("token=$secret end")
        assertEquals(1, hits)
        assertTrue(out.contains("token=$masked end"))
        assertEquals(1, reminderCount(out))
    }

    @Test
    fun `late redaction keeps existing reminder unchanged and reports no hits`() {
        val first = EnvVarRedactor.redactIfEnabled("token=$secret").first
        val lateInput = "$first (exit code 1)"
        val (late, hits) = EnvVarRedactor.redactIfEnabled(lateInput)
        assertEquals(0, hits)
        assertEquals(lateInput, late)
        assertEquals(1, reminderCount(late))
    }

    @Test
    fun `redaction with an existing reminder masks a new value and keeps one reminder`() {
        val masked = EnvVarRedactor.mask(secret)
        val input = "token=$masked\n\n${EnvVarRedactor.SYSTEM_REMINDER}\nmore $secret"
        val (out, hits) = EnvVarRedactor.redactIfEnabled(input)
        assertEquals(1, hits)
        assertFalse(out.contains(secret))
        assertTrue(out.contains("more $masked"))
        assertEquals(1, reminderCount(out))
    }

    @Test
    fun `mask that equals the raw value never duplicates the reminder`() {
        val starred = "ab****cd"
        assertTrue(repo.add("REDACTOR_STARRED", starred))
        val first = EnvVarRedactor.redactIfEnabled("value=$starred")
        assertEquals(1, first.second)
        assertEquals(1, reminderCount(first.first))
        val second = EnvVarRedactor.redactIfEnabled(first.first)
        assertEquals(1, reminderCount(second.first))
        assertEquals(first.first.substringBefore(EnvVarRedactor.SYSTEM_REMINDER),
            second.first.substringBefore(EnvVarRedactor.SYSTEM_REMINDER))
    }

    @Test
    fun `values-only redaction masks without the reminder and respects the toggle`() {
        val masked = EnvVarRedactor.mask(secret)
        val (maskedOnly, hits) = EnvVarRedactor.redactValuesIfEnabled("out=$secret")
        assertEquals(1, hits)
        assertTrue(maskedOnly.contains("out=$masked"))
        assertFalse(maskedOnly.contains(EnvVarRedactor.SYSTEM_REMINDER))

        EnvVarPrivacyStore.setEnabled(false)
        val (untouched, offHits) = EnvVarRedactor.redactIfEnabled("out=$secret")
        assertEquals(0, offHits)
        assertEquals("out=$secret", untouched)
    }

    private fun reminderCount(text: String): Int =
        Regex(Regex.escape(EnvVarRedactor.SYSTEM_REMINDER)).findAll(text).count()
}
