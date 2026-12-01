/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import io.github.proify.lyricon.lyric.model.Song
import kotlin.math.abs

/**
 * 目录源（逐行转逐字）或三方补充生成的原生模型只有正文与逐字时间轴，没有 Apple 自带译文。
 * 这里把同一首歌 Apple 原生对象解析出的译文按行接到补充歌词上：行数一致时按序号、起始时间相近对齐，
 * 否则按正文相同且起始时间相近对齐；对不上的行不带译文。补充歌词已有译文时不改动。
 */
internal object AppleCatalogNativeTranslation {
    private const val INDEX_BEGIN_TOLERANCE_MS = 1_000L
    private const val TEXT_BEGIN_TOLERANCE_MS = 3_000L

    fun hasTranslation(song: Song): Boolean =
        song.lyrics.orEmpty().any { !it.translation.isNullOrBlank() }

    fun carryOver(target: Song, native: Song?): Song {
        native ?: return target
        val id = target.id?.takeIf(String::isNotBlank) ?: return target
        if (native.id != id || hasTranslation(target)) return target
        val targetLines = target.lyrics.orEmpty()
        val nativeLines = native.lyrics.orEmpty()
        if (targetLines.isEmpty() || nativeLines.isEmpty()) return target
        val sameShape = targetLines.size == nativeLines.size
        var carried = 0
        val lines = targetLines.mapIndexed { index, line ->
            val source = nativeLines.getOrNull(index)
                ?.takeIf { sameShape && abs(it.begin - line.begin) <= INDEX_BEGIN_TOLERANCE_MS }
                ?: nativeLines
                    .filter {
                        abs(it.begin - line.begin) <= TEXT_BEGIN_TOLERANCE_MS &&
                            normalized(it.text) == normalized(line.text)
                    }
                    .minByOrNull { abs(it.begin - line.begin) }
            val translation = source?.translation?.takeIf(String::isNotBlank)
                ?: return@mapIndexed line
            carried++
            line.copy(
                translation = translation,
                translationWords = source.translationWords
                    ?.takeIf { it.isNotEmpty() }
                    ?: line.translationWords,
            )
        }
        return if (carried == 0) target else target.copy(lyrics = lines)
    }

    private fun normalized(text: String?): String =
        text.orEmpty().lowercase().filter(Char::isLetterOrDigit)

}
