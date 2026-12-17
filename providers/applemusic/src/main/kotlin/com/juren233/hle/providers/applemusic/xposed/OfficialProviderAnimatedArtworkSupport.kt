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
package com.juren233.hle.providers.applemusic.xposed

import com.juren233.hyperlyricsenhanced.provider.OfficialProviderControlProtocol
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime ABI guard for animated-artwork control frames (`provider-pack-loading.md`).
 *
 * When a newer Apple Music provider pack runs inside an older HyperLyrics-Enhanced Core APK
 * (`< 250228`), parent-first classloading resolves [OfficialProviderControlProtocol] from the Core.
 * Checking once before encoding prevents `NoSuchMethodError` crashes or leaking unconsumed frames.
 */
internal object OfficialProviderAnimatedArtworkSupport {
    private val probeCompleted = AtomicBoolean(false)

    @Volatile
    private var supported: Boolean = false

    fun isSupported(): Boolean {
        if (probeCompleted.get()) return supported
        synchronized(this) {
            if (probeCompleted.get()) return supported
            val available = try {
                OfficialProviderControlProtocol.ANIMATED_ARTWORK_PREFIX.isNotEmpty()
                OfficialProviderControlProtocol::class.java.getMethod(
                    "encodeAnimatedArtwork",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Float::class.javaPrimitiveType,
                )
                true
            } catch (_: Throwable) {
                false
            }
            supported = available
            probeCompleted.set(true)
            return available
        }
    }

    fun isAnimatedArtworkFrame(text: String?): Boolean {
        if (text == null || !isSupported()) return false
        return try {
            text.startsWith(OfficialProviderControlProtocol.ANIMATED_ARTWORK_PREFIX)
        } catch (_: Throwable) {
            false
        }
    }

    fun encodeUpdate(
        currentId: String,
        currentTitle: String,
        currentArtist: String,
        albumId: String = "",
        videoUrl: String,
        previewImageUrl: String = "",
        aspectRatio: Float = 1f,
    ): String? {
        if (!isSupported()) return null
        return try {
            OfficialProviderControlProtocol.encodeAnimatedArtwork(
                currentId = currentId,
                currentTitle = currentTitle,
                currentArtist = currentArtist,
                albumId = albumId,
                videoUrl = videoUrl,
                previewImageUrl = previewImageUrl,
                aspectRatio = aspectRatio,
            )
        } catch (_: LinkageError) {
            supported = false
            null
        }
    }

    fun encodeClear(
        currentId: String = "",
        currentTitle: String = "",
        currentArtist: String = "",
    ): String? {
        if (!isSupported()) return null
        return try {
            OfficialProviderControlProtocol.encodeAnimatedArtworkClear(
                currentId = currentId,
                currentTitle = currentTitle,
                currentArtist = currentArtist,
            )
        } catch (_: LinkageError) {
            supported = false
            null
        }
    }
}
