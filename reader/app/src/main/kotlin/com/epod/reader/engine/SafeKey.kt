package com.epod.reader.engine

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

object SafeKey {
    private val SAFE_STEM_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")
    private const val HEX_CHARS = "0123456789abcdef"

    fun toSafeFileStem(rawId: String): String {
        if (SAFE_STEM_REGEX.matches(rawId)) {
            return rawId
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawId.toByteArray(StandardCharsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        return "id_$hex"
    }

    fun resolveChildFile(parentDir: File, rawId: String, suffix: String): File {
        val stem = toSafeFileStem(rawId)
        val candidate = File(parentDir, "$stem$suffix")
        val parentCanonical = parentDir.canonicalFile
        val candidateCanonical = candidate.canonicalFile
        require(candidateCanonical.parentFile == parentCanonical) {
            "Resolved file escaped parent directory"
        }
        return candidate
    }

    fun resolveChildDir(parentDir: File, rawId: String): File {
        val stem = toSafeFileStem(rawId)
        val candidate = File(parentDir, stem)
        val parentCanonical = parentDir.canonicalFile
        val candidateCanonical = candidate.canonicalFile
        require(candidateCanonical.parentFile == parentCanonical) {
            "Resolved directory escaped parent directory"
        }
        return candidate
    }
}
