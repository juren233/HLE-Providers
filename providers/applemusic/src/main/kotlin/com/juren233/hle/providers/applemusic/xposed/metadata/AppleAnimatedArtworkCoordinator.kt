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

import android.media.MediaMetadata
import com.juren233.hle.providers.applemusic.xposed.AppleProviderEnvironment
import com.juren233.hle.providers.applemusic.xposed.OfficialProviderAnimatedArtworkSupport
import com.juren233.hle.providers.applemusic.xposed.ProviderLogger
import java.text.Normalizer
import java.util.Locale

internal interface AppleAnimatedArtworkCatalogBackend {
    fun querySongEditorialVideos(
        songId: String,
        onResult: (CatalogEditorialVideoExtraction?) -> Unit,
    )
}

/**
 * 3-tier StandBy animated cover coordinator inside Apple Music:
 * 1. Zero-network Tier 1: `PlayerMediaItem.getEditorialVideos()` + enriched `MediaMetadata` extras.
 * 2. Zero-network Tier 2: in-memory albumId-first / songId LRU + negative cache.
 * 3. Gated Tier 3 fallback: `songs` API via `AppleInternalCatalogResolver` (through `AppleCatalogRequestGate`)
 *    when Tier 1/2 miss and StandBy animated cover setting is enabled.
 */
internal class AppleAnimatedArtworkCoordinator(
    private val backend: AppleAnimatedArtworkCatalogBackend,
    private val sendControlFrame: (String) -> Boolean,
    private val isEnabled: () -> Boolean,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val editorialVideosMethodName: () -> String = { "getEditorialVideos" },
    private val albumIdMethodName: () -> String = { "getAlbumSubscriptionStoreId" },
    private val playbackStoreIdMethodName: () -> String = { "getPlaybackStoreId" },
) {
    private enum class ResolutionTier {
        TIER1_MEMORY,
        TIER1_MEDIA_METADATA,
        TIER2_CACHE,
        TIER3_CATALOG,
    }

    private data class CacheEntry(
        val video: SelectedEditorialVideo?,
        val albumId: String,
        val expiresAtMs: Long,
    )

    private data class ActiveTrack(
        val songId: String,
        val catalogQueryId: String?,
        val albumId: String,
        val title: String,
        val artist: String,
        val playbackItem: Any?,
    )

    private val lock = Any()
    private val albumCache = LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true)
    private val songCache = LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true)
    private val inFlightQueries = HashSet<String>()

    private var activeTrack: ActiveTrack? = null
    private var lastMetadataEnrichment: Pair<String, SelectedEditorialVideo>? = null
    private var lastSentFrameSignature: String? = null
    private var lastSentClearTrackKey: String? = null

    fun onPlaybackItemChanged(
        songId: String,
        title: String?,
        artist: String?,
        playbackItem: Any?,
    ) {
        val cleanSongId = songId.trim()
        val cleanTitle = title?.trim().orEmpty()
        val cleanArtist = artist?.trim().orEmpty()
        val rawAlbumId = extractStringGetter(playbackItem, albumIdMethodName())
        val rawPlaybackStoreId = extractStringGetter(playbackItem, playbackStoreIdMethodName())
        val catalogQueryId = resolveNumericCatalogId(cleanSongId, rawPlaybackStoreId)

        val track = ActiveTrack(
            songId = cleanSongId,
            catalogQueryId = catalogQueryId,
            albumId = rawAlbumId,
            title = cleanTitle,
            artist = cleanArtist,
            playbackItem = playbackItem,
        )
        synchronized(lock) {
            activeTrack = track
            lastSentClearTrackKey = null
        }
        resolveForTrack(track)
    }

    fun onMediaMetadataObserved(metadata: MediaMetadata) {
        val rawJson = runCatching {
            metadata.getString(AppleEditorialVideoSelector.METADATA_EXTRA_ALBUM_EDITORIAL_VIDEOS)
                ?.takeIf { it.isNotBlank() }
                ?: metadata.description?.extras?.getString(
                    AppleEditorialVideoSelector.METADATA_EXTRA_ALBUM_EDITORIAL_VIDEOS,
                )
        }.getOrNull() ?: return
        val extracted = AppleEditorialVideoSelector.extractFromEditorialVideosJson(rawJson) ?: return

        val metaSongId = runCatching {
            metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        }.getOrNull()?.trim().orEmpty()
        val metaTitle = runCatching {
            metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
        }.getOrNull()?.trim().orEmpty()
        val metaArtist = runCatching {
            metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
        }.getOrNull()?.trim().orEmpty()

        onMediaMetadataEnrichment(
            songId = metaSongId,
            title = metaTitle,
            artist = metaArtist,
            albumId = "",
            selectedVideo = extracted,
        )
    }

    internal fun onMediaMetadataEnrichment(
        songId: String,
        title: String,
        artist: String,
        albumId: String,
        selectedVideo: SelectedEditorialVideo,
    ) {
        val matchTrack: ActiveTrack?
        synchronized(lock) {
            val identityKey = buildMetadataIdentityKey(songId, title, artist)
            lastMetadataEnrichment = identityKey to selectedVideo
            val current = activeTrack
            val matchesCurrent = current != null && (
                (songId.isNotEmpty() && current.songId == songId) ||
                    (title.isNotEmpty() && normalize(current.title) == normalize(title) &&
                        (artist.isEmpty() || current.artist.isEmpty() ||
                            normalize(current.artist) == normalize(artist)))
                )
            if (matchesCurrent && current != null) {
                val resolvedAlbumId = albumId.ifEmpty { current.albumId }
                putCacheLocked(
                    songId = current.songId,
                    albumId = resolvedAlbumId,
                    video = selectedVideo,
                    ttlMs = POSITIVE_CACHE_TTL_MS,
                )
                matchTrack = current.copy(albumId = resolvedAlbumId)
                activeTrack = matchTrack
            } else {
                if (songId.isNotEmpty() || albumId.isNotEmpty()) {
                    putCacheLocked(
                        songId = songId,
                        albumId = albumId,
                        video = selectedVideo,
                        ttlMs = POSITIVE_CACHE_TTL_MS,
                    )
                }
                matchTrack = null
            }
        }
        if (matchTrack != null && isEnabled()) {
            publishUpdateFrame(
                track = matchTrack,
                video = selectedVideo,
                tier = ResolutionTier.TIER1_MEDIA_METADATA,
            )
        }
    }

    fun onPreferenceChanged() {
        val current = synchronized(lock) {
            lastSentFrameSignature = null
            lastSentClearTrackKey = null
            activeTrack
        } ?: return
        resolveForTrack(current)
    }

    private fun resolveForTrack(track: ActiveTrack) {
        if (!isEnabled()) {
            publishClearIfNeeded(track)
            return
        }

        // Tier 1a: PlayerMediaItem.getEditorialVideos() directly in Apple Music memory
        val tier1Video = AppleEditorialVideoSelector.extractFromPlaybackItem(
            playbackItem = track.playbackItem,
            editorialVideosMethodName = editorialVideosMethodName(),
        )
        if (tier1Video != null) {
            val available = if (AppleProviderEnvironment.diagnosticsEnabled) {
                AppleEditorialVideoSelector.listAvailableFlavorsFromPlaybackItem(
                    playbackItem = track.playbackItem,
                    editorialVideosMethodName = editorialVideosMethodName(),
                )
            } else {
                emptyList()
            }
            synchronized(lock) {
                putCacheLocked(
                    songId = track.songId,
                    albumId = track.albumId,
                    video = tier1Video,
                    ttlMs = POSITIVE_CACHE_TTL_MS,
                )
            }
            publishUpdateFrame(track, tier1Video, ResolutionTier.TIER1_MEMORY, available)
            return
        }

        // Tier 1b: cached enriched MediaMetadata ALBUM_EDITORIAL_VIDEOS
        val tier1MetadataVideo = synchronized(lock) {
            val (key, video) = lastMetadataEnrichment ?: return@synchronized null
            val currentKey = buildMetadataIdentityKey(track.songId, track.title, track.artist)
            if (key == currentKey || (track.title.isNotEmpty() && key.endsWith("|${normalize(track.title)}|${normalize(track.artist)}"))) {
                video
            } else {
                null
            }
        }
        if (tier1MetadataVideo != null) {
            synchronized(lock) {
                putCacheLocked(
                    songId = track.songId,
                    albumId = track.albumId,
                    video = tier1MetadataVideo,
                    ttlMs = POSITIVE_CACHE_TTL_MS,
                )
            }
            publishUpdateFrame(track, tier1MetadataVideo, ResolutionTier.TIER1_MEDIA_METADATA)
            return
        }

        // Tier 2: in-memory albumId-first then songId cache (positive + negative)
        val cachedLookup = synchronized(lock) { lookupCacheLocked(track.albumId, track.songId) }
        if (cachedLookup != null) {
            if (cachedLookup.video != null) {
                val resolvedTrack = if (cachedLookup.albumId.isNotEmpty() && track.albumId.isEmpty()) {
                    track.copy(albumId = cachedLookup.albumId).also { updated ->
                        synchronized(lock) {
                            if (activeTrack?.songId == updated.songId) {
                                activeTrack = updated
                            }
                        }
                    }
                } else {
                    track
                }
                publishUpdateFrame(resolvedTrack, cachedLookup.video, ResolutionTier.TIER2_CACHE)
            } else {
                debugDiag("tier=TIER2_NEG_CACHE_HIT, songId=${track.songId}, albumId=${track.albumId}")
                publishClearIfNeeded(track)
            }
            return
        }

        // Clear previous track's animated artwork while Tier 3 resolves or if non-catalog item
        publishClearIfNeeded(track)

        val queryId = track.catalogQueryId
        if (queryId.isNullOrEmpty()) {
            debugDiag("tier=TIER3_SKIPPED_NON_CATALOG, songId=${track.songId}")
            return
        }

        val shouldFetch = synchronized(lock) {
            if (inFlightQueries.contains(queryId)) {
                false
            } else {
                inFlightQueries.add(queryId)
                true
            }
        }
        if (!shouldFetch) return

        debugDiag("tier=TIER3_CATALOG_QUERY_START, songId=${track.songId}, queryId=$queryId")
        backend.querySongEditorialVideos(queryId) { extraction ->
            synchronized(lock) {
                inFlightQueries.remove(queryId)
            }
            handleCatalogResult(track, queryId, extraction)
        }
    }

    private fun handleCatalogResult(
        requestedTrack: ActiveTrack,
        queryId: String,
        extraction: CatalogEditorialVideoExtraction?,
    ) {
        if (extraction == null) {
            // Transient network/null failure: short cooldown negative cache so UI stays clean without poisoning forever.
            synchronized(lock) {
                putCacheLocked(
                    songId = requestedTrack.songId,
                    albumId = requestedTrack.albumId,
                    video = null,
                    ttlMs = TRANSIENT_ERROR_TTL_MS,
                )
            }
            debugDiag("tier=TIER3_ERROR_OR_NULL, songId=${requestedTrack.songId}, queryId=$queryId")
            return
        }

        val resolvedAlbumId = extraction.albumId.ifEmpty { requestedTrack.albumId }
        val video = extraction.selectedVideo
        synchronized(lock) {
            putCacheLocked(
                songId = requestedTrack.songId,
                albumId = resolvedAlbumId,
                video = video,
                ttlMs = if (video != null) POSITIVE_CACHE_TTL_MS else NEGATIVE_CACHE_TTL_MS,
            )
            if (queryId != requestedTrack.songId) {
                putCacheLocked(
                    songId = queryId,
                    albumId = resolvedAlbumId,
                    video = video,
                    ttlMs = if (video != null) POSITIVE_CACHE_TTL_MS else NEGATIVE_CACHE_TTL_MS,
                )
            }
        }

        val stillCurrent = synchronized(lock) {
            activeTrack?.let { current ->
                current.songId == requestedTrack.songId || current.catalogQueryId == queryId
            } ?: false
        }
        if (!stillCurrent || !isEnabled()) return

        val finalTrack = requestedTrack.copy(albumId = resolvedAlbumId)
        val available = if (AppleProviderEnvironment.diagnosticsEnabled) {
            extraction.availableFlavors
        } else {
            emptyList()
        }
        if (video != null) {
            publishUpdateFrame(finalTrack, video, ResolutionTier.TIER3_CATALOG, available)
        } else {
            debugDiag(
                "tier=TIER3_NO_VIDEO, songId=${requestedTrack.songId}, albumId=$resolvedAlbumId, " +
                    "available=${available.joinToString(",", "[", "]")}",
            )
            publishClearIfNeeded(finalTrack)
        }
    }

    private fun publishUpdateFrame(
        track: ActiveTrack,
        video: SelectedEditorialVideo,
        tier: ResolutionTier,
        availableFlavors: List<String> = emptyList(),
    ) {
        val signature = "${track.songId}|${track.albumId}|${video.videoUrl}|${video.aspectRatio}"
        synchronized(lock) {
            if (lastSentFrameSignature == signature) return
        }
        val frame = OfficialProviderAnimatedArtworkSupport.encodeUpdate(
            currentId = track.songId,
            currentTitle = track.title,
            currentArtist = track.artist,
            albumId = track.albumId,
            videoUrl = video.videoUrl,
            previewImageUrl = video.previewImageUrl,
            aspectRatio = video.aspectRatio,
        ) ?: return
        val sent = sendControlFrame(frame)
        if (sent) {
            synchronized(lock) {
                lastSentFrameSignature = signature
                lastSentClearTrackKey = null
            }
        }
        debugDiag(
            "tier=$tier, sent=$sent, songId=${track.songId}, albumId=${track.albumId}, " +
                "flavor=${video.flavor}, aspect=${video.aspectRatio}, " +
                "available=${availableFlavors.joinToString(",", "[", "]")}",
        )
    }

    private fun publishClearIfNeeded(track: ActiveTrack) {
        val clearKey = "${track.songId}|${track.title}|${track.artist}"
        synchronized(lock) {
            if (lastSentClearTrackKey == clearKey && lastSentFrameSignature == null) return
        }
        val frame = OfficialProviderAnimatedArtworkSupport.encodeClear(
            currentId = track.songId,
            currentTitle = track.title,
            currentArtist = track.artist,
        ) ?: return
        val sent = sendControlFrame(frame)
        if (sent) {
            synchronized(lock) {
                lastSentFrameSignature = null
                lastSentClearTrackKey = clearKey
            }
        }
        debugDiag("tier=CLEAR, sent=$sent, songId=${track.songId}")
    }

    private fun lookupCacheLocked(albumId: String, songId: String): CacheEntry? {
        val now = nowMsProvider()
        if (albumId.isNotEmpty()) {
            val albumEntry = albumCache[albumId]
            if (albumEntry != null) {
                if (now <= albumEntry.expiresAtMs) return albumEntry
                albumCache.remove(albumId)
            }
        }
        if (songId.isNotEmpty()) {
            val songEntry = songCache[songId]
            if (songEntry != null) {
                if (now <= songEntry.expiresAtMs) return songEntry
                songCache.remove(songId)
            }
        }
        return null
    }

    private fun putCacheLocked(
        songId: String,
        albumId: String,
        video: SelectedEditorialVideo?,
        ttlMs: Long,
    ) {
        val entry = CacheEntry(
            video = video,
            albumId = albumId,
            expiresAtMs = nowMsProvider() + ttlMs,
        )
        if (albumId.isNotEmpty()) {
            albumCache[albumId] = entry
            trimCacheLocked(albumCache)
        }
        if (songId.isNotEmpty()) {
            songCache[songId] = entry
            trimCacheLocked(songCache)
        }
    }

    private fun trimCacheLocked(cache: LinkedHashMap<String, CacheEntry>) {
        while (cache.size > MAX_CACHE_ENTRIES) {
            val eldestKey = cache.entries.firstOrNull()?.key ?: break
            cache.remove(eldestKey)
        }
    }

    private fun extractStringGetter(target: Any?, methodName: String): String {
        if (target == null || methodName.isBlank()) return ""
        return runCatching {
            val value = target.javaClass.getMethod(methodName).invoke(target) as? String
            value?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun resolveNumericCatalogId(songId: String, playbackStoreId: String): String? {
        if (isCatalogNumericId(songId)) return songId
        if (isCatalogNumericId(playbackStoreId)) return playbackStoreId
        return null
    }

    private fun isCatalogNumericId(id: String): Boolean =
        id.isNotEmpty() && id.all { it in '0'..'9' }

    private fun buildMetadataIdentityKey(songId: String, title: String, artist: String): String =
        "$songId|${normalize(title)}|${normalize(artist)}"

    private fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return Normalizer.normalize(trimmed, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun debugDiag(message: String) {
        if (AppleProviderEnvironment.diagnosticsEnabled) {
            ProviderLogger.diagnostic("[StandbyAnimatedArtwork] $message")
        }
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 64
        private const val POSITIVE_CACHE_TTL_MS = 4L * 60L * 60L * 1000L
        private const val NEGATIVE_CACHE_TTL_MS = 30L * 60L * 1000L
        private const val TRANSIENT_ERROR_TTL_MS = 60L * 1000L
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
