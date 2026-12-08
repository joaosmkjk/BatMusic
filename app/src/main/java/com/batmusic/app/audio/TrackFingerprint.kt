package com.batmusic.app.audio

import android.content.ContentResolver
import android.net.Uri
import android.provider.MediaStore
import java.security.MessageDigest

/** Shared, versioned source identity for loudness-cache entries. */
data class TrackFingerprint(
    val value: String,
    val cacheable: Boolean
) {
    companion object {
        private const val ALGORITHM_VERSION = 1

        /** Missing or invalid metadata produces an identity that must never be read from or written to cache. */
        fun create(uri: String, sizeBytes: Long?, modifiedSeconds: Long?): TrackFingerprint {
            require(uri.isNotBlank())
            val cacheable = sizeBytes != null && sizeBytes >= 0L &&
                modifiedSeconds != null && modifiedSeconds >= 0L
            val canonical = buildString {
                append("bat-track-fingerprint|")
                append(ALGORITHM_VERSION)
                append('|')
                append(uri.length)
                append(':')
                append(uri)
                append('|')
                append(sizeBytes?.takeIf { it >= 0L } ?: "?")
                append('|')
                append(modifiedSeconds?.takeIf { it >= 0L } ?: "?")
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return TrackFingerprint("trackfp-v$ALGORITHM_VERSION:$digest", cacheable)
        }
    }
}

/** Queries provider metadata on the caller's background dispatcher. */
object TrackFingerprintProvider {
    fun fromContentUri(contentResolver: ContentResolver, uri: Uri): TrackFingerprint {
        var size: Long? = null
        var modified: Long? = null
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val modifiedIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                    if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) modified = cursor.getLong(modifiedIndex)
                }
            }
        }
        return TrackFingerprint.create(uri.toString(), size, modified)
    }
}
