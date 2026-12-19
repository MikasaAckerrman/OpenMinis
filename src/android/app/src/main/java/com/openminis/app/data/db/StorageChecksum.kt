package com.openminis.app.data.db

import java.io.File
import java.security.MessageDigest

/** [P-33 / ZC-PP-025] SHA-256 helper for migration SQL and backup files. */
object StorageChecksum {

    private const val HEX = "0123456789abcdef"
    private const val BUFFER_BYTES = 8_192
    private const val BYTE_MASK = 0xFF
    private const val LOW_NIBBLE = 0x0F
    private const val NIBBLE_SHIFT = 4
    private const val HEX_CHARS_PER_BYTE = 2

    fun sha256(text: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * HEX_CHARS_PER_BYTE)
        for (b in bytes) {
            val v = b.toInt() and BYTE_MASK
            out.append(HEX[v ushr NIBBLE_SHIFT]).append(HEX[v and LOW_NIBBLE])
        }
        return out.toString()
    }
}
