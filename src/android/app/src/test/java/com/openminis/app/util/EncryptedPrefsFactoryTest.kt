package com.openminis.app.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * [P-06] Credential boundary: when the AndroidKeystore-backed encrypted
 * preferences cannot be created, the factory must fail closed (clear exception,
 * no plaintext preference file). Robolectric has no AndroidKeyStore provider,
 * which is exactly the unavailable-keystore condition.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class EncryptedPrefsFactoryTest {

    private fun sharedPrefsFile(context: Context, name: String): File =
        File(File(context.applicationInfo.dataDir, "shared_prefs"), "$name.xml")

    @Test
    fun `safeCreate fails closed with clear error when keystore is unavailable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fileName = "p06_fail_closed"
        val target = sharedPrefsFile(context, fileName)
        target.delete()

        var failure: EncryptedPrefsUnavailableException? = null
        try {
            EncryptedPrefsFactory.safeCreate(context, fileName)
        } catch (e: EncryptedPrefsUnavailableException) {
            failure = e
        }

        assertNotNull("unavailable keystore must fail closed", failure)
        assertTrue(failure!!.message!!.contains(fileName))
        assertTrue(failure.message!!.contains("refusing plaintext fallback"))
        assertFalse("no plaintext preference file may be created", target.exists())
    }

    @Test
    fun `legacy plaintext fallback file is never read or modified`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fileName = "p06_legacy_plain"
        val legacy = context.getSharedPreferences("${fileName}_plain_fallback", Context.MODE_PRIVATE)
        legacy.edit().putString("apikey_test", "sk-legacy-secret").commit()

        var failure: EncryptedPrefsUnavailableException? = null
        try {
            EncryptedPrefsFactory.safeCreate(context, fileName)
        } catch (e: EncryptedPrefsUnavailableException) {
            failure = e
        }

        assertNotNull("must not open legacy plaintext prefs", failure)
        assertFalse(failure!!.message!!.contains("sk-legacy-secret"))
        assertFalse(failure.cause?.message.orEmpty().contains("sk-legacy-secret"))
        assertTrue(legacy.getString("apikey_test", null) == "sk-legacy-secret")
        assertFalse(sharedPrefsFile(context, fileName).exists())
    }

    @Test
    fun `corrupt key material detection walks wrapped causes`() {
        val wrapped = java.security.GeneralSecurityException(
            "failed to decrypt keyset",
            javax.crypto.AEADBadTagException("mac mismatch"),
        )
        assertTrue(EncryptedPrefsFactory.isCorruptKeyMaterial(wrapped))
        assertFalse(EncryptedPrefsFactory.isCorruptKeyMaterial(IllegalStateException("keystore missing")))
    }
}
