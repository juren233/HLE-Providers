/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleLyricsPronunciationAlignerTest {

    @Test
    fun `rewrite splits mis-grouped Cantonese Jyutping TTML spans to match CJK segmentation`() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word" xml:lang="yue-Hant">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <transliterations><transliteration xml:lang="yue-Latn">
                  <text for="L3"><span begin="10.000" end="11.000">zoeng zok</span> <span begin="11.000" end="12.500">tin</span> <span begin="13.000" end="13.500">nei</span> <span begin="13.500" end="14.000">gung</span> <span begin="14.000" end="16.000">ngo</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="10.000" end="16.000" itunes:key="L3"><span begin="10.000" end="11.000">像昨</span><span begin="11.000" end="12.500">天</span> <span begin="13.000" end="13.500">你</span><span begin="13.500" end="14.000">共</span><span begin="14.000" end="16.000">我</span></p>
              </div></body>
            </tt>
        """.trimIndent()

        val rewritten = AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml) { text, _, _ ->
            when (text) {
                "像昨天" -> listOf(0..0, 1..2)
                "你共我" -> listOf(0..0, 1..1, 2..2)
                else -> listOf(0 until text.length)
            }
        }

        assertTrue(
            "Main span 像昨 should be split into 像 and 昨 with matching timings: $rewritten",
            rewritten.contains(
                """<span begin="10.000" end="10.500">像</span><span begin="10.500" end="11.000">昨</span><span begin="11.000" end="12.500">天</span>""",
            ),
        )
        assertTrue(
            "Pronunciation span zoeng zok should be split with identical timings: $rewritten",
            rewritten.contains(
                """<span begin="10.000" end="10.500">zoeng</span> <span begin="10.500" end="11.000">zok</span> <span begin="11.000" end="12.500">tin</span>""",
            ),
        )
    }

    @Test
    fun `rewrite splits 4-char Cantonese span only at CJK boundaries preserving intact inner word`() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <transliterations><transliteration xml:lang="yue-Latn">
                  <text for="L1"><span begin="1.000" end="3.000">naa ho oi min </span><span begin="3.000" end="4.000">jung</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="1.000" end="4.000" itunes:key="L1"><span begin="1.000" end="3.000">那可爱面</span><span begin="3.000" end="4.000">容</span></p>
              </div></body>
            </tt>
        """.trimIndent()

        val rewritten = AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml) { text, _, _ ->
            if (text == "那可爱面容") listOf(0..0, 1..2, 3..4) else listOf(0 until text.length)
        }

        // “那可爱面” 仅在 [1, 2, 1] 边界拆成 “那” / “可爱” / “面”，保留 “可爱” 完整词块。
        assertTrue(
            rewritten.contains(
                """<span begin="1.000" end="1.500">那</span><span begin="1.500" end="2.500">可爱</span><span begin="2.500" end="3.000">面</span>""",
            ),
        )
        assertTrue(
            rewritten.contains(
                """<span begin="1.000" end="1.500">naa</span> <span begin="1.500" end="2.500">ho oi</span> <span begin="2.500" end="3.000">min </span>""",
            ),
        )
    }

    @Test
    fun `rewrite splits fused Mandarin pinyin spans while preserving tone marks capitalization and apostrophes`() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <transliterations><transliteration xml:lang="zh-Latn">
                  <text for="L1"><span begin="2.000" end="3.000">Xiàngzuó</span> <span begin="3.000" end="4.000">tiān</span></text>
                  <text for="L2"><span begin="5.000" end="7.000">Nà kě'ài miàn</span> <span begin="7.000" end="8.000">róng</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="2.000" end="4.000" itunes:key="L1"><span begin="2.000" end="3.000">像昨</span><span begin="3.000" end="4.000">天</span></p>
                <p begin="5.000" end="8.000" itunes:key="L2"><span begin="5.000" end="7.000">那可爱面</span><span begin="7.000" end="8.000">容</span></p>
              </div></body>
            </tt>
        """.trimIndent()

        val rewritten = AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml) { text, _, _ ->
            when (text) {
                "像昨天" -> listOf(0..0, 1..2)
                "那可爱面容" -> listOf(0..0, 1..2, 3..4)
                else -> listOf(0 until text.length)
            }
        }

        assertTrue(
            rewritten.contains("""<span begin="2.000" end="2.500">Xiàng</span> <span begin="2.500" end="3.000">zuó</span>"""),
        )
        assertTrue(
            rewritten.contains("""<span begin="5.000" end="5.500">Nà</span> <span begin="5.500" end="6.500">kě'ài</span> <span begin="6.500" end="7.000">miàn</span>"""),
        )
    }

    @Test
    fun `splitPronunciationText handles complex Mandarin pinyin including umlaut neutral tone and apostrophes`() {
        assertEquals(
            listOf("lǚ", "xíng"),
            AppleLyricsTtmlPronunciationAligner.splitPronunciationText(
                rawPronText = "lǚxíng",
                expectedCharCount = 2,
                chunkSizes = intArrayOf(1, 1),
                language = CjkLyricsHighlightPolicy.LANGUAGE_CHINESE,
                trackLangTag = "zh-Latn",
            ),
        )
        assertEquals(
            listOf("fāng", "àn"),
            AppleLyricsTtmlPronunciationAligner.splitPronunciationText(
                rawPronText = "fāng'àn",
                expectedCharCount = 2,
                chunkSizes = intArrayOf(1, 1),
                language = CjkLyricsHighlightPolicy.LANGUAGE_CHINESE,
                trackLangTag = "zh-Latn",
            ),
        )
        assertEquals(
            listOf("wǒ", "de"),
            AppleLyricsTtmlPronunciationAligner.splitPronunciationText(
                rawPronText = "wǒde",
                expectedCharCount = 2,
                chunkSizes = intArrayOf(1, 1),
                language = CjkLyricsHighlightPolicy.LANGUAGE_CHINESE,
                trackLangTag = "zh-Latn",
            ),
        )
        // 日语熟字训 2 字对 1 音节词块：不可强拆，必须安全返回 null。
        assertNull(
            AppleLyricsTtmlPronunciationAligner.splitPronunciationText(
                rawPronText = "kyou",
                expectedCharCount = 2,
                chunkSizes = intArrayOf(1, 1),
                language = CjkLyricsHighlightPolicy.LANGUAGE_JAPANESE,
                trackLangTag = "ja-Latn",
            ),
        )
    }

    @Test
    fun `rewrite leaves unaligned Japanese kanji spans and line-timed TTML untouched`() {
        val jpTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <transliterations><transliteration xml:lang="ja-Latn">
                  <text for="L1"><span begin="1.000" end="2.000">kyou</span> <span begin="2.000" end="2.500">wa</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="1.000" end="2.500" itunes:key="L1"><span begin="1.000" end="2.000">今日</span><span begin="2.000" end="2.500">は</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val jpRewritten = AppleLyricsTtmlPronunciationAligner.rewrite(jpTtml) { _, _, _ ->
            listOf(0..0, 1..2)
        }
        assertSame("Unaligned Japanese span should return exact original TTML", jpTtml, jpRewritten)

        val lineTimed = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Line"><body><div><p begin="1.000" end="2.000">像昨天</p></div></body></tt>"""
        assertSame(lineTimed, AppleLyricsTtmlPronunciationAligner.rewrite(lineTimed))
    }

    @Test
    fun `allocateSubTimings avoids colliding with reserved begin timestamps`() {
        val reserved = setOf(1_000L, 1_500L)
        val allocated = AppleLyricsTtmlPronunciationAligner.allocateSubTimings(
            beginMs = 1_000L,
            endMs = 2_000L,
            weights = intArrayOf(1, 1),
            reservedBegins = reserved,
        )
        assertNotNull(allocated)
        assertEquals(2, allocated!!.size)
        assertEquals(1_000L, allocated[0].first)
        assertTrue("Second begin must not collide with 1500ms", allocated[1].first != 1_500L)
        assertEquals(allocated[0].second, allocated[1].first)
        assertEquals(2_000L, allocated[1].second)
    }

    @Test
    fun `planPronunciationGroupMerges merges same CJK word vertical groups while respecting spaces gaps and punctuation`() {
        // 拆完 “像昨” 后的《喜欢你》主行：像 | 昨 | 天 (后带空格) | 你 | 共 | 我
        val items = listOf(
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(0, true, "像", 2_500f, 3_000f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(1, true, "昨", 3_000f, 3_600f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(2, true, "天 ", 3_600f, 5_000f, separatedAfter = true),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(3, true, "你", 5_100f, 5_500f, separatedBefore = true),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(4, true, "共", 5_500f, 5_900f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(5, true, "我", 5_900f, 8_000f),
        )
        val merges = AppleLyricsPronunciationGroupAligner.planPronunciationGroupMerges(items) { text, _, _ ->
            when (text) {
                "像昨天" -> listOf(0..0, 1..2)
                "你共我" -> listOf(0..0, 1..1, 2..2)
                else -> listOf(0 until text.length)
            }
        }
        assertEquals(listOf(1..2), merges)

        // “多 冲 动” -> 合并 “冲动” (1..2)，保留 “多” 独立；若有 >160ms 停顿则不合并。
        val chongDong = listOf(
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(0, true, "多", 1_000f, 1_300f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(1, true, "冲", 1_300f, 1_550f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(2, true, "动", 1_550f, 2_400f),
        )
        val mergesCd = AppleLyricsPronunciationGroupAligner.planPronunciationGroupMerges(chongDong) { text, _, _ ->
            if (text == "多冲动") listOf(0..0, 1..2) else listOf(0 until text.length)
        }
        assertEquals(listOf(1..2), mergesCd)

        // 超过 160ms 间隔或中间带标点/非垂直组时不合并
        val gapped = listOf(
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(0, true, "冲", 1_000f, 1_300f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(1, true, "动", 1_600f, 2_200f),
        )
        assertTrue(
            AppleLyricsPronunciationGroupAligner.planPronunciationGroupMerges(gapped) { _, _, _ -> listOf(0..1) }.isEmpty(),
        )

        val punct = listOf(
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(0, true, "冲，", 1_000f, 1_300f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(1, true, "动", 1_300f, 1_800f),
        )
        assertTrue(
            AppleLyricsPronunciationGroupAligner.planPronunciationGroupMerges(punct) { _, _, _ -> listOf(0..1) }.isEmpty(),
        )

        val nonVertical = listOf(
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(0, true, "冲", 1_000f, 1_300f),
            AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(1, false, "动", 1_300f, 1_800f),
        )
        assertTrue(
            AppleLyricsPronunciationGroupAligner.planPronunciationGroupMerges(nonVertical) { _, _, _ -> listOf(0..1) }.isEmpty(),
        )
    }

    @Test
    fun `rewrite also splits mis-grouped Chinese main spans when TTML has no transliterations`() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
              <body><div>
                <p begin="10.000" end="13.000" itunes:key="L1"><span begin="10.000" end="11.000">像昨</span><span begin="11.000" end="13.000">天</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val rewritten = AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml) { text, _, _ ->
            if (text == "像昨天") listOf(0..0, 1..2) else listOf(0 until text.length)
        }
        assertFalse(rewritten.contains(">像昨<"))
        assertTrue(
            rewritten.contains("""<span begin="10.000" end="10.500">像</span><span begin="10.500" end="11.000">昨</span>"""),
        )
    }

    @Test
    fun `rewrite handles pretty-printed newlines and namespace-prefixed transliteration tags`() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <itunes:transliterations><itunes:transliteration xml:lang="yue-Latn">
                  <itunes:text for="L1">
                    <span begin="1.000" end="2.600">waan sau syut mung</span>
                    <span begin="2.600" end="3.400">waa</span>
                  </itunes:text>
                </itunes:transliteration></itunes:transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="1.000" end="3.400" itunes:key="L1">
                  <span begin="1.000" end="2.600">挽手说梦</span>
                  <span begin="2.600" end="3.400">话</span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()
        val rewritten = AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml) { text, _, _ ->
            if (text == "挽手说梦话") listOf(0..1, 2..4) else listOf(0 until text.length)
        }
        assertFalse("挽手说梦 should be split across 挽手 | 说梦话", rewritten.contains(">挽手说梦<"))
        assertTrue(rewritten.contains("""<span begin="1.000" end="1.800">挽手</span><span begin="1.800" end="2.600">说梦</span>"""))
        assertTrue(rewritten.contains("""<span begin="1.000" end="1.800">waan sau</span> <span begin="1.800" end="2.600">syut mung</span>"""))
    }

    @Test
    fun `rewrite splits zh-Hans replacement translation script track in lockstep with body and zh-Latn-jyutping transliteration`() {
        val rawTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word" xml:lang="zh-Hant">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations>
                  <translation type="replacement" xml:lang="zh-Hans">
                    <text for="L1"><span begin="1:05.000" end="1:06.000" xmlns="http://www.w3.org/ns/ttml">像昨</span><span begin="1:06.000" end="1:07.500" xmlns="http://www.w3.org/ns/ttml">天</span></text>
                  </translation>
                  <translation type="subtitle" xml:lang="en">
                    <text for="L1">Just like yesterday</text>
                  </translation>
                </translations>
                <transliterations><transliteration xml:lang="zh-Latn-jyutping">
                  <text for="L1"><span begin="1:05.000" end="1:06.000">zoeng zok</span> <span begin="1:06.000" end="1:07.500">tin</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="1:05.000" end="1:07.500" itunes:key="L1"><span begin="1:05.000" end="1:06.000">像昨</span><span begin="1:06.000" end="1:07.500">天</span></p>
              </div></body>
            </tt>
        """.trimIndent()

        val rewritten = AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml) { text, _, _ ->
            if (text == "像昨天") listOf(0..0, 1..2) else listOf(0 until text.length)
        }

        // body、replacement 脚本替换轨（含原 xmlns 属性）与 zh-Latn-jyutping 发音轨必须同步拆分且时间戳完全一致
        assertTrue(
            "Body span should be split with m:ss.mmm timestamps: $rewritten",
            rewritten.contains(
                """<span begin="1:05.000" end="1:05.500">像</span><span begin="1:05.500" end="1:06.000">昨</span><span begin="1:06.000" end="1:07.500">天</span>""",
            ),
        )
        assertTrue(
            "zh-Hans replacement script span must be split in lockstep preserving xmlns: $rewritten",
            rewritten.contains(
                """<span begin="1:05.000" end="1:05.500" xmlns="http://www.w3.org/ns/ttml">像</span><span begin="1:05.500" end="1:06.000" xmlns="http://www.w3.org/ns/ttml">昨</span><span begin="1:06.000" end="1:07.500" xmlns="http://www.w3.org/ns/ttml">天</span>""",
            ),
        )
        assertTrue(
            "Pronunciation span must match replacement script begin timestamps: $rewritten",
            rewritten.contains(
                """<span begin="1:05.000" end="1:05.500">zoeng</span> <span begin="1:05.500" end="1:06.000">zok</span> <span begin="1:06.000" end="1:07.500">tin</span>""",
            ),
        )
        // subtitle 翻译轨原样保留
        assertTrue(rewritten.contains("""<text for="L1">Just like yesterday</text>"""))
    }

    @Test
    fun `rewrite skips splitting across all tracks when replacement script span is missing or has mismatched char count`() {
        val mismatchedLengthTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="zh-Hant">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations><translation type="replacement" xml:lang="zh-Hans">
                  <text for="L1"><span begin="10.000" end="11.000">像昨儿</span><span begin="11.000" end="12.500">天</span></text>
                </translation></translations>
                <transliterations><transliteration xml:lang="zh-Latn-jyutping">
                  <text for="L1"><span begin="10.000" end="11.000">zoeng zok</span> <span begin="11.000" end="12.500">tin</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="10.000" end="12.500" itunes:key="L1"><span begin="10.000" end="11.000">像昨</span><span begin="11.000" end="12.500">天</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val resMismatch = AppleLyricsTtmlPronunciationAligner.rewrite(mismatchedLengthTtml) { text, _, _ ->
            if (text == "像昨天") listOf(0..0, 1..2) else listOf(0 until text.length)
        }
        assertSame("Mismatched replacement script length must abort split across all tracks", mismatchedLengthTtml, resMismatch)

        val missingSpanTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="zh-Hant">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations><translation type="replacement" xml:lang="zh-Hans">
                  <text for="L1"><span begin="11.000" end="12.500">天</span></text>
                </translation></translations>
                <transliterations><transliteration xml:lang="zh-Latn-jyutping">
                  <text for="L1"><span begin="10.000" end="11.000">zoeng zok</span> <span begin="11.000" end="12.500">tin</span></text>
                </transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="10.000" end="12.500" itunes:key="L1"><span begin="10.000" end="11.000">像昨</span><span begin="11.000" end="12.500">天</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val resMissing = AppleLyricsTtmlPronunciationAligner.rewrite(missingSpanTtml) { text, _, _ ->
            if (text == "像昨天") listOf(0..0, 1..2) else listOf(0 until text.length)
        }
        assertSame("Missing replacement script span must abort split across all tracks", missingSpanTtml, resMissing)
    }

    @Test
    fun `splitPronunciationText does not route zh-Latn-jyutping to Mandarin pinyin DP and formatTtmlTimestamp matches Apple format`() {
        // Apple 粤拼轨道标记为 zh-Latn-jyutping，token 数量少于字数时不得交给普通话拼音 DP 硬拆
        assertNull(
            AppleLyricsTtmlPronunciationAligner.splitPronunciationText(
                rawPronText = "masi",
                expectedCharCount = 2,
                chunkSizes = intArrayOf(1, 1),
                language = CjkLyricsHighlightPolicy.LANGUAGE_CHINESE,
                trackLangTag = "zh-Latn-jyutping",
            ),
        )
        assertEquals("0.000", AppleLyricsTtmlPronunciationAligner.formatTtmlTimestamp(0L))
        assertEquals("10.500", AppleLyricsTtmlPronunciationAligner.formatTtmlTimestamp(10_500L))
        assertEquals("1:05.050", AppleLyricsTtmlPronunciationAligner.formatTtmlTimestamp(65_050L))
        assertEquals("1:02:03.004", AppleLyricsTtmlPronunciationAligner.formatTtmlTimestamp(3_723_004L))
    }
}
