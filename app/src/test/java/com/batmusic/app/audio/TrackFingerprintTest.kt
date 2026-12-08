package com.batmusic.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackFingerprintTest {
    @Test
    fun sameSourceMetadataProducesSameCacheIdentity() {
        val first = TrackFingerprint.create("content://media/external/audio/42", 1_234L, 1_700_000_000L)
        val second = TrackFingerprint.create("content://media/external/audio/42", 1_234L, 1_700_000_000L)

        assertEquals(first, second)
        assertTrue(first.cacheable)
        assertTrue(first.value.startsWith("trackfp-v1:"))
    }

    @Test
    fun uriSizeOrModificationChangeInvalidatesIdentity() {
        val original = TrackFingerprint.create("content://media/audio/42", 1_234L, 100L)

        assertNotEquals(original.value, TrackFingerprint.create("content://media/audio/43", 1_234L, 100L).value)
        assertNotEquals(original.value, TrackFingerprint.create("content://media/audio/42", 1_235L, 100L).value)
        assertNotEquals(original.value, TrackFingerprint.create("content://media/audio/42", 1_234L, 101L).value)
    }

    @Test
    fun missingOrInvalidMetadataDisablesCacheIdentity() {
        val missing = TrackFingerprint.create("content://media/audio/42", null, 100L)
        val negative = TrackFingerprint.create("content://media/audio/42", 1_234L, -1L)

        assertFalse(missing.cacheable)
        assertFalse(negative.cacheable)
        assertNotEquals(missing.value, TrackFingerprint.create("content://media/audio/42", 1_234L, 100L).value)
    }
}
