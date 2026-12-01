/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import java.util.Locale

/**
 * Single source for the language of the lyrics/translation/pronunciation menu shown inside
 * Apple Music. Chinese when the host process locale is Chinese, English otherwise, matching the
 * main app's default (Chinese) and `values-en` split. Traditional Chinese locales get the
 * Simplified text converted by [AppleTraditionalChineseText] for their variant.
 */
internal object AppleMenuText {
    /** Tests pin the language here (true = Simplified Chinese); production follows the host process locale. */
    @Volatile
    internal var chineseOverride: Boolean? = null

    private val variant: AppleChineseVariant?
        get() = when (chineseOverride) {
            true -> AppleChineseVariant.SIMPLIFIED
            false -> null
            null -> appleChineseVariantOf(Locale.getDefault())
        }

    private val isChinese: Boolean
        get() = variant != null

    @Suppress("UNCHECKED_CAST")
    fun <T> pick(zh: T, en: T): T {
        val current = variant ?: return en
        return when (zh) {
            is String -> AppleTraditionalChineseText.convert(zh, current) as T
            is Pair<*, *> -> {
                val first = zh.first
                val second = zh.second
                if (first is String && second is String) {
                    Pair(
                        AppleTraditionalChineseText.convert(first, current),
                        AppleTraditionalChineseText.convert(second, current),
                    ) as T
                } else {
                    zh
                }
            }
            else -> zh
        }
    }

    /** Chinese joins the source and content words directly; English separates them. */
    fun join(source: String, content: String): String = if (isChinese) source + content else "$source $content"
}

internal enum class AppleChineseVariant {
    /** 简体中文。 */
    SIMPLIFIED,

    /** 繁体中文（通用）：只换字形，不换用词。 */
    TRADITIONAL,

    /** 繁体中文（香港），澳门同样归入此类。 */
    HONG_KONG,

    /** 繁体中文（台湾）。 */
    TAIWAN,
}

/**
 * 系统语言归类：非中文返回 null（显示英文）；显式 Hans 文字一律简体；
 * 否则地区 TW 为台湾、HK/MO 为香港，其余显式 Hant 为通用繁体，剩下的中文按简体。
 */
internal fun appleChineseVariantOf(locale: Locale): AppleChineseVariant? {
    if (locale.language != Locale.CHINESE.language) return null
    val script = locale.script.lowercase(Locale.ROOT)
    val region = locale.country.uppercase(Locale.ROOT)
    return when {
        script == "hans" -> AppleChineseVariant.SIMPLIFIED
        region == "TW" -> AppleChineseVariant.TAIWAN
        region == "HK" || region == "MO" -> AppleChineseVariant.HONG_KONG
        script == "hant" -> AppleChineseVariant.TRADITIONAL
        else -> AppleChineseVariant.SIMPLIFIED
    }
}
