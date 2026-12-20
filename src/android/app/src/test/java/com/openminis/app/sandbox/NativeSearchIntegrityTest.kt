package com.openminis.app.sandbox

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** [P-39] Native ripgrep binary pin and file digest helper. */
class NativeSearchIntegrityTest {

    @Test
    fun `sha256Hex returns the standard digest`() {
        val file = File.createTempFile("minis-sha-", ".txt")
        try {
            file.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                sha256Hex(file),
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun `sha256Hex returns null for a missing file`() {
        assertNull(sha256Hex(File("/nonexistent/minis-sha-test")))
    }

    @Test
    fun `bundled librg matches the runtime pin when sources are on disk`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var found: File? = null
        var hops = 0
        while (dir != null && found == null && hops < 8) {
            for (rel in listOf(
                "src/android/app/src/main/jniLibs/arm64-v8a/librg.so",
                "src/main/jniLibs/arm64-v8a/librg.so",
            )) {
                val candidate = File(dir, rel)
                if (candidate.isFile) {
                    found = candidate
                    break
                }
            }
            dir = dir.parentFile
            hops++
        }
        assumeTrue("librg.so is not on disk", found != null)
        assertEquals(RG_EXPECTED_SHA256, sha256Hex(found!!))
        assertEquals(30, RG_DEFAULT_TIMEOUT_SEC)
    }
}
