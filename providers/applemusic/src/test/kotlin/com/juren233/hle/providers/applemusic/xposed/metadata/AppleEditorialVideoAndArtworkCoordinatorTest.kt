/*
 * Copyright 2026 juren233
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.juren233.hle.providers.applemusic.xposed.metadata

import com.juren233.hle.providers.applemusic.xposed.OfficialProviderAnimatedArtworkSupport
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderControlProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleEditorialVideoAndArtworkCoordinatorTest {
    private enum class FakeFlavor(private val title: String) {
        DETAIL_SQUARE("motionDetailSquare"),
        SQUARE_1X1("motionSquareVideo1x1"),
        BACKGROUND_1X1("backgroundMotion1x1"),
        DETAIL_TALL("motionDetailTall"),
        TALL_3X4("motionTallVideo3x4"),
        WIDE_16X9("motionMedium16x9"),
        ;

        fun getTitle(): String = title
    }

    private class FakeEditorialVideo(
        private val hlsUrl: String? = null,
        private val videoUrl: String? = null,
        private val assetUrl: String? = null,
        private val previewUrl: String? = null,
    ) {
        fun getHlsVideoUrl(): String? = hlsUrl
        fun getVideo(): String? = videoUrl
        fun getVideoAssetUrl(): String? = assetUrl
        fun getPreviewFrameImageUrl(): String? = previewUrl
    }

    private class FakePlaybackItem(
        private val videos: Map<Any, Any?> = emptyMap(),
        private val albumId: String = "",
        private val playbackStoreId: String = "",
    ) {
        fun getEditorialVideos(): Map<Any, Any?> = videos
        fun getAlbumSubscriptionStoreId(): String = albumId
        fun getPlaybackStoreId(): String = playbackStoreId
    }

    private class FakeRelationship(private val entities: List<Any>) {
        fun getEntities(): List<Any> = entities
    }

    private class FakeCatalogEntity(
        private val id: String,
        private val videos: Map<Any, Any?> = emptyMap(),
        private val relationships: Map<String, Any> = emptyMap(),
    ) {
        fun getId(): String = id
        fun getEditorialVideos(): Map<Any, Any?> = videos
        fun getRelationships(): Map<String, Any> = relationships
    }

    private class FakeCatalogResponse(private val entities: List<FakeCatalogEntity>) {
        fun getData(): List<FakeCatalogEntity> = entities
    }

    @Test
    fun `flavor priority prefers tall 3x4 over square in exact spec order and falls back to square`() {
        val allFlavors = mapOf(
            FakeFlavor.WIDE_16X9 to FakeEditorialVideo(hlsUrl = "https://example.com/wide.m3u8"),
            FakeFlavor.BACKGROUND_1X1 to FakeEditorialVideo(hlsUrl = "https://example.com/bg1x1.m3u8"),
            FakeFlavor.SQUARE_1X1 to FakeEditorialVideo(hlsUrl = "https://example.com/sq1x1.m3u8"),
            FakeFlavor.DETAIL_SQUARE to FakeEditorialVideo(
                hlsUrl = "https://example.com/detailSq.m3u8",
                previewUrl = "https://example.com/previewSq.jpg",
            ),
            FakeFlavor.TALL_3X4 to FakeEditorialVideo(hlsUrl = "https://example.com/tall34.m3u8"),
            FakeFlavor.DETAIL_TALL to FakeEditorialVideo(
                hlsUrl = "https://example.com/detailTall.m3u8",
                previewUrl = "https://example.com/previewTall.jpg",
            ),
        )
        val first = AppleEditorialVideoSelector.selectFromEditorialVideoMap(allFlavors)
        assertNotNull(first)
        assertEquals("motionDetailTall", first!!.flavor)
        assertEquals("https://example.com/detailTall.m3u8", first.videoUrl)
        assertEquals("https://example.com/previewTall.jpg", first.previewImageUrl)
        assertEquals(0.75f, first.aspectRatio, 0.001f)
        assertEquals(
            listOf(
                "motionMedium16x9",
                "backgroundMotion1x1",
                "motionSquareVideo1x1",
                "motionDetailSquare",
                "motionTallVideo3x4",
                "motionDetailTall",
            ),
            AppleEditorialVideoSelector.listAvailableFlavors(allFlavors),
        )

        val tall34AndSquare = mapOf(
            FakeFlavor.DETAIL_SQUARE to FakeEditorialVideo(videoUrl = "https://example.com/detailSq.m3u8"),
            FakeFlavor.TALL_3X4 to FakeEditorialVideo(videoUrl = "https://example.com/tall34.m3u8"),
        )
        val second = AppleEditorialVideoSelector.selectFromEditorialVideoMap(tall34AndSquare)
        assertNotNull(second)
        assertEquals("motionTallVideo3x4", second!!.flavor)
        assertEquals(0.75f, second.aspectRatio, 0.001f)

        val squareFallback = mapOf(
            FakeFlavor.BACKGROUND_1X1 to FakeEditorialVideo(assetUrl = "https://example.com/bg.m3u8"),
            FakeFlavor.SQUARE_1X1 to FakeEditorialVideo(assetUrl = "https://example.com/sq.m3u8"),
            FakeFlavor.DETAIL_SQUARE to FakeEditorialVideo(assetUrl = "https://example.com/detailSq.m3u8"),
        )
        val third = AppleEditorialVideoSelector.selectFromEditorialVideoMap(squareFallback)
        assertNotNull(third)
        assertEquals("motionDetailSquare", third!!.flavor)
        assertEquals(1f, third.aspectRatio, 0.001f)
    }

    @Test
    fun `extracts editorial video from MediaMetadata JSON extras and catalog response`() {
        val rawJson = """
            {
              "motionSquareVideo1x1": {
                "video": "https://cdn.example.com/album.m3u8",
                "previewFrame": {
                  "url": "https://cdn.example.com/frame.jpg"
                }
              }
            }
        """.trimIndent()
        val fromJson = AppleEditorialVideoSelector.extractFromEditorialVideosJson(rawJson)
        assertNotNull(fromJson)
        assertEquals("motionSquareVideo1x1", fromJson!!.flavor)
        assertEquals("https://cdn.example.com/album.m3u8", fromJson.videoUrl)
        assertEquals("https://cdn.example.com/frame.jpg", fromJson.previewImageUrl)
        assertEquals(1f, fromJson.aspectRatio, 0.001f)

        val albumEntity = FakeCatalogEntity(
            id = "album_99",
            videos = mapOf(
                "backgroundMotion1x1" to FakeEditorialVideo(hlsUrl = "https://cdn.example.com/bg.m3u8"),
            ),
        )
        val songEntity = FakeCatalogEntity(
            id = "song_11",
            videos = emptyMap(),
            relationships = mapOf("albums" to FakeRelationship(listOf(albumEntity))),
        )
        val catalogExtracted = AppleEditorialVideoSelector.extractFromCatalogResponse(
            response = FakeCatalogResponse(listOf(songEntity)),
            targetSongId = "song_11",
            responseDataMethodName = "getData",
            entityIdMethodName = "getId",
            entityRelationshipsMethodName = "getRelationships",
            relationshipEntitiesMethodName = "getEntities",
            entityEditorialVideosMethodName = "getEditorialVideos",
        )
        assertNotNull(catalogExtracted)
        assertEquals("song_11", catalogExtracted!!.songId)
        assertEquals("album_99", catalogExtracted.albumId)
        assertEquals("https://cdn.example.com/bg.m3u8", catalogExtracted.selectedVideo?.videoUrl)
    }

    @Test
    fun `three-tier resolution reuses album cache, negative cache, and skips backend when disabled`() {
        var enabled = true
        val sentFrames = ArrayList<String>()
        val backendCalls = ArrayList<String>()
        val pendingBackendCallbacks = ArrayList<(CatalogEditorialVideoExtraction?) -> Unit>()
        var nowMs = 1_000L

        val coordinator = AppleAnimatedArtworkCoordinator(
            backend = object : AppleAnimatedArtworkCatalogBackend {
                override fun querySongEditorialVideos(
                    songId: String,
                    onResult: (CatalogEditorialVideoExtraction?) -> Unit,
                ) {
                    backendCalls.add(songId)
                    pendingBackendCallbacks.add(onResult)
                }
            },
            sendControlFrame = { frame ->
                sentFrames.add(frame)
                true
            },
            isEnabled = { enabled },
            nowMsProvider = { nowMs },
        )

        // Tier 1 hit: no catalog query triggered
        coordinator.onPlaybackItemChanged(
            songId = "1001",
            title = "Track One",
            artist = "Artist A",
            playbackItem = FakePlaybackItem(
                albumId = "album_A",
                videos = mapOf(
                    "motionDetailSquare" to FakeEditorialVideo(hlsUrl = "https://cdn.example.com/a.m3u8"),
                ),
            ),
        )
        assertTrue(backendCalls.isEmpty())
        assertEquals(1, sentFrames.size)
        val frame1 = OfficialProviderControlProtocol.decodeAnimatedArtwork(sentFrames.last())
        assertNotNull(frame1)
        assertFalse(frame1!!.clear)
        assertEquals("1001", frame1.currentId)
        assertEquals("album_A", frame1.albumId)
        assertEquals("https://cdn.example.com/a.m3u8", frame1.videoUrl)

        // Tier 2 album cache hit: second song on album_A has no item videos yet, still zero network
        coordinator.onPlaybackItemChanged(
            songId = "1002",
            title = "Track Two",
            artist = "Artist A",
            playbackItem = FakePlaybackItem(albumId = "album_A"),
        )
        assertTrue(backendCalls.isEmpty())
        val frame2 = OfficialProviderControlProtocol.decodeAnimatedArtwork(sentFrames.last())
        assertEquals("1002", frame2?.currentId)
        assertEquals("https://cdn.example.com/a.m3u8", frame2?.videoUrl)

        // Tier 3 catalog fallback when missing in Tier 1 & Tier 2
        coordinator.onPlaybackItemChanged(
            songId = "2001",
            title = "Track Three",
            artist = "Artist B",
            playbackItem = FakePlaybackItem(albumId = "album_B"),
        )
        // Clears previous animated artwork immediately while Tier 3 resolves
        val clearFrame = OfficialProviderControlProtocol.decodeAnimatedArtwork(sentFrames.last())
        assertTrue(clearFrame?.clear == true)
        assertEquals(listOf("2001"), backendCalls)

        // Tier 3 completes with empty video -> negative cache recorded for album_B & 2001
        pendingBackendCallbacks.removeAt(0).invoke(
            CatalogEditorialVideoExtraction(songId = "2001", albumId = "album_B", selectedVideo = null),
        )

        // Another song from album_B should hit negative cache with zero network
        coordinator.onPlaybackItemChanged(
            songId = "2002",
            title = "Track Four",
            artist = "Artist B",
            playbackItem = FakePlaybackItem(albumId = "album_B"),
        )
        assertEquals(1, backendCalls.size)

        // Local track without catalog id skips Tier 3
        coordinator.onPlaybackItemChanged(
            songId = "i.localTrack123",
            title = "Local",
            artist = "Unknown",
            playbackItem = FakePlaybackItem(),
        )
        assertEquals(1, backendCalls.size)

        // Late Tier 1 MediaMetadata enrichment upgrades active song immediately
        coordinator.onMediaMetadataEnrichment(
            songId = "i.localTrack123",
            title = "Local",
            artist = "Unknown",
            albumId = "",
            selectedVideo = SelectedEditorialVideo(
                flavor = "motionDetailTall",
                videoUrl = "https://cdn.example.com/local-tall.m3u8",
                previewImageUrl = "",
                aspectRatio = 0.75f,
            ),
        )
        val upgraded = OfficialProviderControlProtocol.decodeAnimatedArtwork(sentFrames.last())
        assertEquals("https://cdn.example.com/local-tall.m3u8", upgraded?.videoUrl)
        assertEquals(0.75f, upgraded?.aspectRatio ?: 0f, 0.001f)

        // Disabling clears state and never calls backend
        enabled = false
        coordinator.onPreferenceChanged()
        assertTrue(OfficialProviderControlProtocol.decodeAnimatedArtwork(sentFrames.last())?.clear == true)
        coordinator.onPlaybackItemChanged(
            songId = "3001",
            title = "Track Five",
            artist = "Artist C",
            playbackItem = FakePlaybackItem(),
        )
        assertEquals(1, backendCalls.size)
        assertNull(pendingBackendCallbacks.firstOrNull())
        assertTrue(OfficialProviderAnimatedArtworkSupport.isSupported())
    }
}
