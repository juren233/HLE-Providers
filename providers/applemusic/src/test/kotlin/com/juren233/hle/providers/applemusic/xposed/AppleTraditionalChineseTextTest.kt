/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Locale

class AppleTraditionalChineseTextTest {
    private lateinit var originalLocale: Locale

    @Before
    fun rememberLocale() {
        originalLocale = Locale.getDefault()
        AppleMenuText.chineseOverride = null
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
        AppleMenuText.chineseOverride = null
    }

    @Test
    fun `system locales are classified into simplified, generic traditional, Hong Kong and Taiwan`() {
        val expected = linkedMapOf(
            "zh" to AppleChineseVariant.SIMPLIFIED,
            "zh-CN" to AppleChineseVariant.SIMPLIFIED,
            "zh-Hans" to AppleChineseVariant.SIMPLIFIED,
            "zh-Hans-CN" to AppleChineseVariant.SIMPLIFIED,
            "zh-SG" to AppleChineseVariant.SIMPLIFIED,
            "zh-Hans-HK" to AppleChineseVariant.SIMPLIFIED,
            "zh-Hans-TW" to AppleChineseVariant.SIMPLIFIED,
            "zh-Hant" to AppleChineseVariant.TRADITIONAL,
            "zh-Hant-SG" to AppleChineseVariant.TRADITIONAL,
            "zh-Hant-CN" to AppleChineseVariant.TRADITIONAL,
            "zh-HK" to AppleChineseVariant.HONG_KONG,
            "zh-Hant-HK" to AppleChineseVariant.HONG_KONG,
            "zh-MO" to AppleChineseVariant.HONG_KONG,
            "zh-Hant-MO" to AppleChineseVariant.HONG_KONG,
            "zh-TW" to AppleChineseVariant.TAIWAN,
            "zh-Hant-TW" to AppleChineseVariant.TAIWAN,
        )
        expected.forEach { (tag, variant) ->
            assertEquals(tag, variant, appleChineseVariantOf(Locale.forLanguageTag(tag)))
        }
        listOf("en-US", "ja-JP", "ko-KR").forEach { tag ->
            assertNull(tag, appleChineseVariantOf(Locale.forLanguageTag(tag)))
        }
    }

    @Test
    fun `translation source dialog follows the system locale's Chinese variant`() {
        fun texts(tag: String): List<String> {
            Locale.setDefault(Locale.forLanguageTag(tag))
            return listOf(
                AppleMenuText.pick("选择翻译来源", "Choose Translation Source"),
                AppleMenuText.pick("暂无翻译", "No translation"),
                AppleMenuText.pick("上次检索暂无翻译 · 点击重试", "No translation last time · Tap to retry"),
                AppleMenuText.pick("翻译匹配度${100}%", "Translation match 100%"),
                AppleMenuText.pick("当前使用", "In use"),
                AppleMenuText.pick("清除当前歌曲缓存歌词", "Clear Cached Lyrics for This Song"),
                AppleMenuText.pick("歌词需更新？清除缓存可重新获取", "Lyrics outdated?"),
                AppleMenuText.pick("Apple Music 自带翻译", "Apple Music's own translation"),
                AppleMenuText.pick("未启用任何在线来源", "No online sources enabled"),
            )
        }
        assertEquals(
            listOf(
                "选择翻译来源", "暂无翻译", "上次检索暂无翻译 · 点击重试", "翻译匹配度100%", "当前使用",
                "清除当前歌曲缓存歌词", "歌词需更新？清除缓存可重新获取", "Apple Music 自带翻译",
                "未启用任何在线来源",
            ),
            texts("zh-Hans-CN"),
        )
        assertEquals(
            listOf(
                "選擇翻譯來源", "暫無翻譯", "上次檢索暫無翻譯 · 點擊重試", "翻譯匹配度100%", "當前使用",
                "清除當前歌曲緩存歌詞", "歌詞需更新？清除緩存可重新獲取", "Apple Music 自帶翻譯",
                "未啟用任何在線來源",
            ),
            texts("zh-Hant"),
        )
        assertEquals(
            listOf(
                "選擇翻譯來源", "暫無翻譯", "上次搜尋沒有翻譯 · 按一下重試", "翻譯匹配度100%", "目前使用",
                "清除目前歌曲的緩存歌詞", "歌詞需更新？清除緩存可重新載入", "Apple Music 內置翻譯",
                "未啟用任何網上來源",
            ),
            texts("zh-Hant-HK"),
        )
        assertEquals(
            listOf(
                "選擇翻譯來源", "尚無翻譯", "上次搜尋沒有翻譯 · 點一下重試", "翻譯匹配度100%", "目前使用",
                "清除目前歌曲的快取歌詞", "歌詞需更新？清除快取可重新取得", "Apple Music 內建翻譯",
                "未啟用任何線上來源",
            ),
            texts("zh-Hant-TW"),
        )
        Locale.setDefault(Locale.forLanguageTag("en-US"))
        assertEquals("Choose Translation Source", AppleMenuText.pick("选择翻译来源", "Choose Translation Source"))
    }

    @Test
    fun `lyrics menu labels and poster texts convert per variant`() {
        Locale.setDefault(Locale.forLanguageTag("zh-Hant-TW"))
        assertEquals("QQ翻譯", AppleMenuText.join(AppleMenuText.pick("QQ", "QQ"), AppleMenuText.pick("翻译", "Translation")))
        assertEquals("已儲存至相簿 Pictures/HLE", AppleMenuText.pick("已保存到相册 Pictures/HLE", "Saved"))
        assertEquals("正在產生圖片…", AppleMenuText.pick("正在生成图片…", "Creating image…"))
        assertEquals("在 " to " 中開啟", AppleMenuText.pick("在 " to " 中打开", "Open in " to ""))
        Locale.setDefault(Locale.forLanguageTag("zh-Hant-HK"))
        assertEquals("正在生成圖片…", AppleMenuText.pick("正在生成图片…", "Creating image…"))
        assertEquals("正在儲存圖片…", AppleMenuText.pick("正在保存图片…", "Saving image…"))
        assertEquals("掃碼收聽完整歌曲", AppleMenuText.pick("扫码收听完整歌曲", "Scan to listen"))
        Locale.setDefault(Locale.forLanguageTag("zh-Hant"))
        assertEquals("在 " to " 中打開", AppleMenuText.pick("在 " to " 中打开", "Open in " to ""))
        assertEquals("網易雲音樂", AppleMenuText.pick("网易云音乐", "NetEase Cloud Music"))
    }

    @Test
    fun `every Chinese menu text in the plugin is fully covered by the traditional tables`() {
        val sourceRoot = File("src/main/kotlin")
        assertTrue("source root missing: ${sourceRoot.absolutePath}", sourceRoot.isDirectory)
        val literal = Regex("""AppleMenuText\.pick\(\s*"((?:[^"\\]|\\.)*)"""")
        val texts = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> literal.findAll(file.readText()).map { it.groupValues[1] } }
            .toMutableList()
        texts += listOf("扫码收听完整歌曲", "在 ", " 中打开")
        assertTrue("too few menu texts found: ${texts.size}", texts.size >= 50)
        val unmapped = texts.flatMap { text ->
            text.filter { it in '一'..'鿿' }
                .filter { it !in AppleTraditionalChineseText.CHARACTERS && it !in SAME_IN_TRADITIONAL }
                .map { "$it($text)" }
        }
        assertTrue("新文案里有未归类的字，请加入字表或同形字集合：$unmapped", unmapped.isEmpty())
        listOf(
            AppleChineseVariant.TRADITIONAL,
            AppleChineseVariant.HONG_KONG,
            AppleChineseVariant.TAIWAN,
        ).forEach { variant ->
            texts.forEach { text ->
                val converted = AppleTraditionalChineseText.convert(text, variant)
                val leftover = converted.filter { it in AppleTraditionalChineseText.CHARACTERS }
                assertTrue("$variant: $text -> $converted 仍有简体字 $leftover", leftover.isEmpty())
            }
        }
    }

    private companion object {
        /** 插件文案里简繁同形的字。 */
        const val SAME_IN_TRADITIONAL =
            "上中享任何使保信充全其分切到前匹原取句可在失字存完已度息成我打找收整新易曲更未次" +
                "歌正清源片狗生用的相示索缺翻自行逐配酷重除需音"
    }
}
