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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

internal data class SelectedEditorialVideo(
    val flavor: String,
    val videoUrl: String,
    val previewImageUrl: String,
    val aspectRatio: Float,
)

internal data class CatalogEditorialVideoExtraction(
    val songId: String,
    val albumId: String,
    val selectedVideo: SelectedEditorialVideo?,
    val availableFlavors: List<String> = emptyList(),
)

/**
 * Picks the optimal animated cover flavor from Apple Music `EditorialVideo` models or JSON maps.
 * Priority: 3:4 tall (`motionDetailTall` > `motionTallVideo3x4`) for borderless full-bleed playback,
 * then 1:1 square (`motionDetailSquare` > `motionSquareVideo1x1` > `backgroundMotion1x1`) fallback.
 */
internal object AppleEditorialVideoSelector {
    const val METADATA_EXTRA_ALBUM_EDITORIAL_VIDEOS =
        "com.apple.android.music.playback.metadata.ALBUM_EDITORIAL_VIDEOS"

    private data class FlavorSpec(
        val key: String,
        val aliases: Set<String>,
        val aspectRatio: Float,
    )

    private val FLAVOR_PRIORITY = listOf(
        FlavorSpec(
            key = "motionDetailTall",
            aliases = setOf("motiondetailtall", "detail_tall"),
            aspectRatio = 0.75f,
        ),
        FlavorSpec(
            key = "motionTallVideo3x4",
            aliases = setOf("motiontallvideo3x4", "tall_3x4", "motionportraitclip"),
            aspectRatio = 0.75f,
        ),
        FlavorSpec(
            key = "motionDetailSquare",
            aliases = setOf("motiondetailsquare", "detail_square"),
            aspectRatio = 1f,
        ),
        FlavorSpec(
            key = "motionSquareVideo1x1",
            aliases = setOf("motionsquarevideo1x1", "square_1x1", "vipsquare", "vip_square"),
            aspectRatio = 1f,
        ),
        FlavorSpec(
            key = "backgroundMotion1x1",
            aliases = setOf("backgroundmotion1x1", "background_motion_1x1", "motionartistsquare1x1", "motion_artist_square_1x1"),
            aspectRatio = 1f,
        ),
    )

    fun extractFromPlaybackItem(
        playbackItem: Any?,
        editorialVideosMethodName: String = "getEditorialVideos",
    ): SelectedEditorialVideo? {
        if (playbackItem == null) return null
        val rawMap = invokeNoArg(playbackItem, editorialVideosMethodName) as? Map<*, *> ?: return null
        return selectFromEditorialVideoMap(rawMap)
    }

    fun listAvailableFlavorsFromPlaybackItem(
        playbackItem: Any?,
        editorialVideosMethodName: String = "getEditorialVideos",
    ): List<String> {
        if (playbackItem == null) return emptyList()
        val rawMap = invokeNoArg(playbackItem, editorialVideosMethodName) as? Map<*, *> ?: return emptyList()
        return listAvailableFlavors(rawMap)
    }

    fun listAvailableFlavors(rawMap: Map<*, *>?): List<String> {
        if (rawMap.isNullOrEmpty()) return emptyList()
        val result = ArrayList<String>(rawMap.size)
        for ((rawKey, rawValue) in rawMap) {
            if (rawKey == null || rawValue == null || rawValue is JsonNull) continue
            val keyText = extractFlavorKey(rawKey)
            if (keyText.isNotEmpty()) {
                result.add(keyText)
            }
        }
        return result
    }

    fun extractFromEditorialVideosJson(rawJson: String?): SelectedEditorialVideo? {
        val text = rawJson?.trim().orEmpty()
        if (text.isEmpty() || !text.startsWith("{")) return null
        return runCatching {
            val root = Json.parseToJsonElement(text) as? JsonObject ?: return null
            val map = LinkedHashMap<String, Any?>(root.size)
            for ((k, v) in root) {
                if (v !is JsonNull) {
                    map[k] = v
                }
            }
            selectFromEditorialVideoMap(map)
        }.getOrNull()
    }

    fun selectFromEditorialVideoMap(rawMap: Map<*, *>?): SelectedEditorialVideo? {
        if (rawMap.isNullOrEmpty()) return null

        val normalizedEntries = ArrayList<Pair<String, Any>>(rawMap.size)
        for ((rawKey, rawValue) in rawMap) {
            if (rawKey == null || rawValue == null || rawValue is JsonNull) continue
            val keyText = extractFlavorKey(rawKey)
            if (keyText.isNotEmpty()) {
                normalizedEntries.add(keyText to rawValue)
            }
        }
        if (normalizedEntries.isEmpty()) return null

        for (spec in FLAVOR_PRIORITY) {
            for ((keyText, value) in normalizedEntries) {
                val lower = keyText.lowercase(Locale.ROOT)
                if (lower == spec.key.lowercase(Locale.ROOT) || lower in spec.aliases) {
                    val extracted = extractVideoFields(spec.key, spec.aspectRatio, value)
                    if (extracted != null) return extracted
                }
            }
        }
        return null
    }

    fun extractFromCatalogResponse(
        response: Any?,
        targetSongId: String,
        responseDataMethodName: String,
        entityIdMethodName: String,
        entityRelationshipsMethodName: String,
        relationshipEntitiesMethodName: String,
        entityEditorialVideosMethodName: String,
    ): CatalogEditorialVideoExtraction? {
        if (response == null) return null
        val rawData = invokeNoArg(response, responseDataMethodName) ?: return null
        val entities = when (rawData) {
            is Array<*> -> rawData.filterNotNull()
            is Iterable<*> -> rawData.filterNotNull()
            else -> return null
        }
        if (entities.isEmpty()) return null

        val matchedEntity = entities.firstOrNull { entity ->
            (invokeNoArg(entity, entityIdMethodName) as? String)?.trim() == targetSongId
        } ?: entities.first()

        val resolvedSongId = (invokeNoArg(matchedEntity, entityIdMethodName) as? String)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: targetSongId
        val resolvedAlbumId = extractFirstAlbumId(
            entity = matchedEntity,
            entityRelationshipsMethodName = entityRelationshipsMethodName,
            relationshipEntitiesMethodName = relationshipEntitiesMethodName,
            entityIdMethodName = entityIdMethodName,
        ).orEmpty()

        val directVideos = invokeNoArg(matchedEntity, entityEditorialVideosMethodName) as? Map<*, *>
        val directSelected = selectFromEditorialVideoMap(directVideos)
        val albumVideos = if (directSelected == null) {
            extractAlbumEntity(
                entity = matchedEntity,
                entityRelationshipsMethodName = entityRelationshipsMethodName,
                relationshipEntitiesMethodName = relationshipEntitiesMethodName,
            )?.let { albumEntity ->
                invokeNoArg(albumEntity, entityEditorialVideosMethodName) as? Map<*, *>
            }
        } else {
            null
        }
        val selected = directSelected ?: selectFromEditorialVideoMap(albumVideos)
        val available = listAvailableFlavors(directVideos).ifEmpty { listAvailableFlavors(albumVideos) }

        return CatalogEditorialVideoExtraction(
            songId = resolvedSongId,
            albumId = resolvedAlbumId,
            selectedVideo = selected,
            availableFlavors = available,
        )
    }

    private fun extractFirstAlbumId(
        entity: Any,
        entityRelationshipsMethodName: String,
        relationshipEntitiesMethodName: String,
        entityIdMethodName: String,
    ): String? {
        val albumEntity = extractAlbumEntity(
            entity = entity,
            entityRelationshipsMethodName = entityRelationshipsMethodName,
            relationshipEntitiesMethodName = relationshipEntitiesMethodName,
        ) ?: return null
        return (invokeNoArg(albumEntity, entityIdMethodName) as? String)?.trim()?.takeIf(String::isNotEmpty)
    }

    private fun extractAlbumEntity(
        entity: Any,
        entityRelationshipsMethodName: String,
        relationshipEntitiesMethodName: String,
    ): Any? {
        val relationships = invokeNoArg(entity, entityRelationshipsMethodName) as? Map<*, *> ?: return null
        val albumRel = relationships["albums"] ?: return null
        val relEntities = invokeNoArg(albumRel, relationshipEntitiesMethodName) ?: return null
        return when (relEntities) {
            is Array<*> -> relEntities.firstOrNull()
            is Iterable<*> -> relEntities.firstOrNull()
            else -> null
        }
    }

    private fun extractFlavorKey(rawKey: Any): String {
        if (rawKey is String) return rawKey.trim()
        val title = (invokeNoArg(rawKey, "getTitle") as? String)?.trim()
        if (!title.isNullOrEmpty()) return title
        return (rawKey as? Enum<*>)?.name?.trim() ?: rawKey.toString().trim()
    }

    private fun extractVideoFields(
        flavor: String,
        defaultAspectRatio: Float,
        rawValue: Any,
    ): SelectedEditorialVideo? {
        val (videoUrl, previewUrl) = when (rawValue) {
            is JsonObject -> extractFromJsonObject(rawValue)
            is Map<*, *> -> extractFromValueMap(rawValue)
            else -> extractFromReflectedEditorialVideo(rawValue)
        }
        val cleanVideoUrl = videoUrl?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: return null
        val cleanPreview = previewUrl?.trim()
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            .orEmpty()
        return SelectedEditorialVideo(
            flavor = flavor,
            videoUrl = cleanVideoUrl,
            previewImageUrl = cleanPreview,
            aspectRatio = defaultAspectRatio,
        )
    }

    private fun extractFromJsonObject(obj: JsonObject): Pair<String?, String?> {
        fun stringValue(map: JsonObject, key: String): String? =
            (map[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

        val videoUrl = listOf("hlsVideoUrl", "video", "videoAssetUrl")
            .firstNotNullOfOrNull { key -> stringValue(obj, key) }
        val previewDirect = stringValue(obj, "previewFrameImageUrl")
        val previewFrameUrl = previewDirect ?: (obj["previewFrame"] as? JsonObject)
            ?.let { frame ->
                stringValue(frame, "url") ?: stringValue(frame, "imageUrl")
            }
        return videoUrl to previewFrameUrl
    }

    private fun extractFromValueMap(map: Map<*, *>): Pair<String?, String?> {
        val videoUrl = listOf("hlsVideoUrl", "video", "videoAssetUrl")
            .firstNotNullOfOrNull { key -> (map[key] as? String)?.takeIf { it.isNotBlank() } }
        val previewDirect = (map["previewFrameImageUrl"] as? String)?.takeIf { it.isNotBlank() }
        val previewFrameUrl = previewDirect ?: (map["previewFrame"] as? Map<*, *>)
            ?.let { frame ->
                (frame["url"] as? String)?.takeIf { it.isNotBlank() }
                    ?: (frame["imageUrl"] as? String)?.takeIf { it.isNotBlank() }
            }
        return videoUrl to previewFrameUrl
    }

    private fun extractFromReflectedEditorialVideo(obj: Any): Pair<String?, String?> {
        val videoUrl = listOf("getHlsVideoUrl", "getVideo", "getVideoAssetUrl")
            .firstNotNullOfOrNull { methodName ->
                (invokeNoArg(obj, methodName) as? String)?.takeIf { it.isNotBlank() }
            }
        val previewUrl = (invokeNoArg(obj, "getPreviewFrameImageUrl") as? String)
            ?.takeIf { it.isNotBlank() }
        return videoUrl to previewUrl
    }

    private fun invokeNoArg(target: Any, methodName: String): Any? =
        runCatching {
            val method = target.javaClass.getMethod(methodName)
            if (!method.isAccessible) method.isAccessible = true
            method.invoke(target)
        }.getOrElse {
            runCatching {
                var cls: Class<*>? = target.javaClass
                while (cls != null) {
                    val m = cls.declaredMethods.firstOrNull {
                        it.name == methodName && it.parameterCount == 0
                    }
                    if (m != null) {
                        m.isAccessible = true
                        return@runCatching m.invoke(target)
                    }
                    cls = cls.superclass
                }
                null
            }.getOrNull()
        }
}
