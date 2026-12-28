package com.juren233.hle.providers.applemusic.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppleOriginalMetadataCacheTest {
    @Test
    fun `keeps an independent twenty thousand entry cache`() {
        assertEquals(20_000, AppleOriginalMetadataCache.MAX_ENTRIES)
    }

    @Test
    fun `extracts numeric media id from original metadata cache keys`() {
        assertEquals("280798617", originalCacheKeyMediaId(originalSongCacheKey("280798617")))
        assertEquals("1682457852", originalCacheKeyMediaId(originalDirectEntityCacheKey(LocalizedEntityType.ALBUM, "1682457852")))
        assertEquals("16789930", originalCacheKeyMediaId(originalDirectEntityCacheKey(LocalizedEntityType.ARTIST, "16789930")))
        assertEquals("914664926", originalCacheKeyMediaId(originalEntityCacheKey(LocalizedEntityType.ALBUM, "zh-Hans-CN", "914664926")))
        assertNull(originalCacheKeyMediaId("original_v2:ALBUM:l.t8oq8Fo"))
        assertNull(originalCacheKeyMediaId("no-numeric-tail"))
    }

    @Test
    fun `per-id write revisions isolate unrelated writes and match direct or lookup ids`() {
        val revisions = AppleOriginalCacheWriteRevisions()
        val albumId = "1631223933"
        val altLookupId = "6817062182"

        val initial = revisions.revisionFor(albumId, listOf(altLookupId))
        revisions.recordGlobalWarm()
        val afterWarm = revisions.revisionFor(albumId, listOf(altLookupId))
        assertNotEquals(initial, afterWarm)

        // Writing an unrelated song or artist must NOT invalidate the missed album's revision.
        revisions.recordPut(originalSongCacheKey("280798617"))
        revisions.recordPut(originalDirectEntityCacheKey(LocalizedEntityType.ARTIST, "16789930"))
        assertEquals(afterWarm, revisions.revisionFor(albumId, listOf(altLookupId)))

        // Writing an alternate lookupId for the same album MUST advance its revision.
        revisions.recordPut(originalDirectEntityCacheKey(LocalizedEntityType.ALBUM, altLookupId))
        val afterLookupPut = revisions.revisionFor(albumId, listOf(altLookupId))
        assertNotEquals(afterWarm, afterLookupPut)

        // Writing the direct album ID MUST advance its revision again.
        revisions.recordPut(originalDirectEntityCacheKey(LocalizedEntityType.ALBUM, albumId))
        assertNotEquals(afterLookupPut, revisions.revisionFor(albumId, listOf(altLookupId)))
    }
}
