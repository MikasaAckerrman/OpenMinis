package com.openminis.app.util

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException

/**
 * [P-06] Raised when encrypted credential storage cannot be opened.
 *
 * The message names the logical preference file (never a credential value) and
 * states the policy: the factory refuses to fall back to plaintext storage.
 */
class EncryptedPrefsUnavailableException(
    val fileName: String,
    cause: Throwable,
) : IllegalStateException(
    "Encrypted credential storage '$fileName' is unavailable " +
        "(${cause.javaClass.simpleName}); refusing plaintext fallback.",
    cause,
)

/**
 * T-android-keystore-aead-fail / P-06: fail-closed wrapper around
 * [EncryptedSharedPreferences.create].
 *
 * The default create flow throws `AEADBadTagException` (wrapped as
 * `GeneralSecurityException`) when the AndroidKeystore master key can no
 * longer decrypt the Tink keyset blob — observed on Samsung One UI /
 * Android 16 after backup-restore or biometric re-enroll.
 *
 * Strategy:
 *  1. Try the normal create.
 *  2. Only when the failure is corrupt key material (`AEADBadTagException` /
 *     `BadPaddingException`): drop the encrypted XML file + the on-disk Tink
 *     keyset prefs file + the AndroidKeystore alias, then retry once. The
 *     user loses stored credentials (they need to re-paste their API key /
 *     re-login OAuth) but the app boots.
 *  3. If create still fails (or failed for any non-corruption reason, e.g.
 *     unavailable keystore): log a secret-free error and throw
 *     [EncryptedPrefsUnavailableException]. There is NO plaintext fallback,
 *     and legacy unencrypted preference files are never read automatically.
 */
object EncryptedPrefsFactory {
    private const val TAG = "EncryptedPrefsFactory"
    private const val MAX_CAUSE_DEPTH = 16

    private sealed interface BuildResult {
        data class Ok(val prefs: SharedPreferences) : BuildResult
        data class Failed(val error: Exception) : BuildResult
    }

    fun safeCreate(context: Context, fileName: String): SharedPreferences {
        return when (val first = attemptBuild(context, fileName)) {
            is BuildResult.Ok -> first.prefs
            is BuildResult.Failed -> {
                Log.w(TAG, "create('$fileName') failed (${first.error.javaClass.simpleName})")
                if (isCorruptKeyMaterial(first.error)) {
                    // The encrypted XML + Tink keyset blob + master-key alias
                    // all need to go. The Tink keyset lives in its own
                    // __androidx_security_crypto_encrypted_prefs__ file keyed
                    // by the SP file name; drop both so create() regenerates.
                    wipeEncryptedState(context, fileName)
                    when (val retry = attemptBuild(context, fileName)) {
                        is BuildResult.Ok -> retry.prefs
                        is BuildResult.Failed -> {
                            Log.e(
                                TAG,
                                "rebuild('$fileName') after wipe failed " +
                                    "(${retry.error.javaClass.simpleName})",
                                retry.error,
                            )
                            throw EncryptedPrefsUnavailableException(fileName, retry.error)
                        }
                    }
                } else {
                    Log.e(
                        TAG,
                        "encrypted prefs '$fileName' unavailable " +
                            "(${first.error.javaClass.simpleName}); refusing plaintext fallback",
                        first.error,
                    )
                    throw EncryptedPrefsUnavailableException(fileName, first.error)
                }
            }
        }
    }

    private fun attemptBuild(context: Context, fileName: String): BuildResult = try {
        BuildResult.Ok(build(context, fileName))
    } catch (e: GeneralSecurityException) {
        BuildResult.Failed(e)
    } catch (e: IOException) {
        BuildResult.Failed(e)
    } catch (e: ProviderException) {
        BuildResult.Failed(e)
    } catch (e: IllegalStateException) {
        BuildResult.Failed(e)
    }

    private fun build(context: Context, fileName: String): SharedPreferences {
        val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            fileName,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    internal fun isCorruptKeyMaterial(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is AEADBadTagException || current is BadPaddingException) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    private fun wipeEncryptedState(context: Context, fileName: String) {
        // XML file the SP itself reads/writes.
        runCatching {
            val dir = File(context.applicationInfo.dataDir, "shared_prefs")
            File(dir, "$fileName.xml").delete()
            // Tink keyset blob is stashed in this companion prefs file.
            File(dir, "__androidx_security_crypto_encrypted_prefs__.xml").delete()
        }.onFailure { Log.w(TAG, "wipe prefs files failed: ${it.message}") }

        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                ks.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }.onFailure { Log.w(TAG, "wipe master-key alias failed: ${it.message}") }
    }
}
