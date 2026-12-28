/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Apple Music 逐字 TTML 的 CJK 发音分词对齐预处理器。
 *
 * 在 `TTMLParserNative.songInfoFromTTML(String)` 解析前，按 [CjkLyricsHighlightPolicy] 的 CJK 分词边界，
 * 仅对被 Apple 原生 TTML 错合跨词的多字 CJK `<span>`（例如把「像昨天」错切成「像昨」+「天」）进行精准拆分，
 * 并同步拆分 `<transliterations>` 内对应 `begin` 时间戳的发音 `<span>`：
 * - 粤拼与空格分隔的拼音 / 韩语罗马音直接按空格 1:1 对齐；
 * - 普通话连写拼音（含声调或轻声，如 `xiàngzuó`、`kě'ài`、`zuótiān`）走完整标准普通话音节 DP 切分；
 * - 日语熟字训或无法确定性对齐的发音词块原样保留，绝不硬拆破坏发音；
 * - 拆分后的子 `<span>` 严格保证单调递增、互不碰撞的毫秒级 `begin` 时间戳，规避 Apple `kka.Z` 按 `begin`
 *   复用视图的重复键崩溃；
 * - 不合并不同时间戳的单字 `<span>`（避免抹平真实单字节奏），同词合组交由 `kka.Z` 视图层完成。
 */
internal object AppleLyricsTtmlPronunciationAligner {

    private val TIMING_WORD_REGEX = Regex("""\bitunes:timing\s*=\s*["']Word["']""", RegexOption.IGNORE_CASE)
    private val BODY_OPEN_REGEX = Regex("""<(?:[\w.-]+:)?body\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val BODY_CLOSE_REGEX = Regex("""</(?:[\w.-]+:)?body\s*>""", RegexOption.IGNORE_CASE)
    private val TRANSLATIONS_OPEN_REGEX = Regex("""<(?:[\w.-]+:)?translations\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val TRANSLATIONS_CLOSE_REGEX = Regex("""</(?:[\w.-]+:)?translations\s*>""", RegexOption.IGNORE_CASE)
    private val TRANSLATION_BLOCK_REGEX = Regex(
        """<(?:[\w.-]+:)?translation\b([^>]*)>([\s\S]*?)</(?:[\w.-]+:)?translation\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val TRANSLITERATIONS_OPEN_REGEX = Regex("""<(?:[\w.-]+:)?transliterations\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val TRANSLITERATIONS_CLOSE_REGEX = Regex("""</(?:[\w.-]+:)?transliterations\s*>""", RegexOption.IGNORE_CASE)
    private val TRANSLITERATION_BLOCK_REGEX = Regex(
        """<(?:[\w.-]+:)?transliteration\b([^>]*)>([\s\S]*?)</(?:[\w.-]+:)?transliteration\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val TEXT_FOR_REGEX = Regex(
        """<(?:[\w.-]+:)?text\b([^>]*)>([\s\S]*?)</(?:[\w.-]+:)?text\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val PARAGRAPH_REGEX = Regex(
        """<(?:[\w.-]+:)?p\b([^>]*)>([\s\S]*?)</(?:[\w.-]+:)?p\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val SPAN_TAG_REGEX = Regex("""<(/?)(?:[\w.-]+:)?span\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val ATTR_REGEX = Regex("""([\w.:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val BEGIN_ATTR_REGEX = Regex("""(\bbegin\s*=\s*)(?:"[^"]*"|'[^']*')""", RegexOption.IGNORE_CASE)
    private val END_ATTR_REGEX = Regex("""(\bend\s*=\s*)(?:"[^"]*"|'[^']*')""", RegexOption.IGNORE_CASE)

    private data class SpanToken(
        val tagStart: Int,
        val tagEnd: Int,
        val attrsRaw: String,
        val innerRaw: String,
        val plainText: String,
        val coreText: String,
        val beginMs: Long,
        val endMs: Long,
        val isBackground: Boolean,
        val hasLeadingSpaceBefore: Boolean,
    )

    private data class TextReplacement(
        val start: Int,
        val end: Int,
        val replacement: String,
    )

    private data class PronTrackLine(
        val langTag: String,
        val mainSpansByBegin: Map<Long, SpanToken>,
        val allBegins: Set<Long>,
    )

    private data class ScriptTrackLine(
        val langTag: String,
        val mainSpansByBegin: Map<Long, SpanToken>,
        val allBegins: Set<Long>,
    )

    /**
     * 对齐 TTML 字符串中的跨词错切 CJK 词块；无需修改或解析不匹配时直接返回原字符串引用。
     */
    fun rewrite(
        ttml: String,
        segmenter: (String, Int, BooleanArray?) -> List<IntRange> = CjkLyricsHighlightPolicy::segmentCjkRanges,
    ): String {
        if (ttml.isEmpty() || !TIMING_WORD_REGEX.containsMatchIn(ttml)) return ttml

        val bodyOpen = BODY_OPEN_REGEX.find(ttml) ?: return ttml
        val bodyClose = BODY_CLOSE_REGEX.find(ttml, bodyOpen.range.last + 1) ?: return ttml
        val bodyStart = bodyOpen.range.last + 1
        val bodyEnd = bodyClose.range.first
        if (bodyEnd <= bodyStart) return ttml

        // 1a) 解析 <head> 中的 <translations> 替换脚本轨（type="replacement" 或省略 type 且含逐字 <span>）。
        // Apple Music libandroidappmusic.so SongInfoParser::parseTranslations 将此类轨道注册为
        // SongInfo::addScript，在简体系统（zh_CN）调用 setScript("zh-Hans") 后直接替换主词 getWords()；
        // 若只拆 <body> 与 <transliterations> 而漏拆替换脚本轨，getWords() 仍保留旧 begin，
        // 导致 kka.Z 按 begin 查 pronMap 时丢失被拆出的后续音节（发音歌词少词）。
        val scriptTracksByLineKey = LinkedHashMap<String, MutableList<ScriptTrackLine>>()
        val unsafeScriptLineKeys = HashSet<String>()
        var hasScriptReplacementTracks = false
        val translationsOpen = TRANSLATIONS_OPEN_REGEX.find(ttml)
        val translationsClose = translationsOpen?.let { TRANSLATIONS_CLOSE_REGEX.find(ttml, it.range.last + 1) }
        if (translationsOpen != null && translationsClose != null && translationsClose.range.first > translationsOpen.range.last) {
            val blockBase = translationsOpen.range.last + 1
            val blockContent = ttml.substring(blockBase, translationsClose.range.first)
            for (tMatch in TRANSLATION_BLOCK_REGEX.findAll(blockContent)) {
                val tAttrs = parseAttributes(tMatch.groupValues[1])
                val type = tAttrs["type"]?.trim().orEmpty()
                if (type.isNotEmpty() && !type.equals("replacement", ignoreCase = true)) continue
                val langTag = tAttrs["xml:lang"] ?: tAttrs["lang"] ?: ""
                val innerGroup = tMatch.groups[2] ?: continue
                val innerBase = blockBase + innerGroup.range.first
                val innerXml = innerGroup.value
                for (textMatch in TEXT_FOR_REGEX.findAll(innerXml)) {
                    val textAttrs = parseAttributes(textMatch.groupValues[1])
                    val lineKey = textAttrs["for"]?.trim().orEmpty()
                    if (lineKey.isEmpty()) continue
                    val textBodyGroup = textMatch.groups[2] ?: continue
                    val textBodyBase = innerBase + textBodyGroup.range.first
                    val spans = extractLeafTimedSpans(ttml, textBodyBase, textBodyBase + textBodyGroup.value.length)
                    if (spans.isEmpty()) continue
                    hasScriptReplacementTracks = true
                    val byBegin = LinkedHashMap<Long, SpanToken>(spans.size)
                    val allBegins = HashSet<Long>(spans.size * 2)
                    var duplicateMainBegin = false
                    for (sp in spans) {
                        allBegins.add(sp.beginMs)
                        if (!sp.isBackground) {
                            if (byBegin.put(sp.beginMs, sp) != null) {
                                duplicateMainBegin = true
                            }
                        }
                    }
                    if (duplicateMainBegin) {
                        unsafeScriptLineKeys.add(lineKey)
                    } else {
                        scriptTracksByLineKey.getOrPut(lineKey) { ArrayList(2) }
                            .add(ScriptTrackLine(langTag, byBegin, allBegins))
                    }
                }
            }
        }

        // 1b) 解析 <head> 中的 <transliterations>（若存在），按 lineKey 汇总所有发音轨道。
        val hasTransliterations: Boolean
        val pronTracksByLineKey = LinkedHashMap<String, MutableList<PronTrackLine>>()
        val unsafePronLineKeys = HashSet<String>()
        val translitOpen = TRANSLITERATIONS_OPEN_REGEX.find(ttml)
        val translitClose = translitOpen?.let { TRANSLITERATIONS_CLOSE_REGEX.find(ttml, it.range.last + 1) }
        if (translitOpen != null && translitClose != null && translitClose.range.first > translitOpen.range.last) {
            hasTransliterations = true
            val blockBase = translitOpen.range.last + 1
            val blockContent = ttml.substring(blockBase, translitClose.range.first)
            for (tMatch in TRANSLITERATION_BLOCK_REGEX.findAll(blockContent)) {
                val tAttrs = parseAttributes(tMatch.groupValues[1])
                val langTag = tAttrs["xml:lang"] ?: tAttrs["lang"] ?: ""
                val innerGroup = tMatch.groups[2] ?: continue
                val innerBase = blockBase + innerGroup.range.first
                val innerXml = innerGroup.value
                for (textMatch in TEXT_FOR_REGEX.findAll(innerXml)) {
                    val textAttrs = parseAttributes(textMatch.groupValues[1])
                    val lineKey = textAttrs["for"]?.trim().orEmpty()
                    if (lineKey.isEmpty()) continue
                    val textBodyGroup = textMatch.groups[2] ?: continue
                    val textBodyBase = innerBase + textBodyGroup.range.first
                    val spans = extractLeafTimedSpans(ttml, textBodyBase, textBodyBase + textBodyGroup.value.length)
                    if (spans.isEmpty()) continue
                    val byBegin = LinkedHashMap<Long, SpanToken>(spans.size)
                    val allBegins = HashSet<Long>(spans.size * 2)
                    var duplicateMainBegin = false
                    for (sp in spans) {
                        allBegins.add(sp.beginMs)
                        if (!sp.isBackground) {
                            if (byBegin.put(sp.beginMs, sp) != null) {
                                duplicateMainBegin = true
                            }
                        }
                    }
                    if (duplicateMainBegin) {
                        unsafePronLineKeys.add(lineKey)
                    } else {
                        pronTracksByLineKey.getOrPut(lineKey) { ArrayList(2) }
                            .add(PronTrackLine(langTag, byBegin, allBegins))
                    }
                }
            }
        } else {
            hasTransliterations = false
        }

        // 2) 扫描 <body> 内每个 <p>，只拆分被我们的 CJK 分词切开的多字错块。
        val replacements = ArrayList<TextReplacement>()
        val bodySlice = ttml.substring(bodyStart, bodyEnd)
        for (pMatch in PARAGRAPH_REGEX.findAll(bodySlice)) {
            val pAttrs = parseAttributes(pMatch.groupValues[1])
            val lineKey = (pAttrs["itunes:key"] ?: pAttrs["key"]).orEmpty().trim()
            if (lineKey.isNotEmpty() && (lineKey in unsafeScriptLineKeys || lineKey in unsafePronLineKeys)) {
                continue
            }
            if (hasScriptReplacementTracks && lineKey.isEmpty()) continue
            val pBodyGroup = pMatch.groups[2] ?: continue
            val pBodyStart = bodyStart + pBodyGroup.range.first
            val pBodyEnd = pBodyStart + pBodyGroup.value.length
            val allSpans = extractLeafTimedSpans(ttml, pBodyStart, pBodyEnd)
            if (allSpans.isEmpty()) continue

            val mainSpans = allSpans.filter { !it.isBackground }
            if (mainSpans.isEmpty()) continue

            val combinedCore = buildString(mainSpans.size * 2) {
                for (sp in mainSpans) append(sp.coreText)
            }
            if (combinedCore.isEmpty()) continue
            val language = CjkLyricsHighlightPolicy.detectLineCjkLanguage(combinedCore) ?: continue

            val tracks = if (lineKey.isNotEmpty()) pronTracksByLineKey[lineKey].orEmpty() else emptyList()
            val scriptTracks = if (lineKey.isNotEmpty()) scriptTracksByLineKey[lineKey].orEmpty() else emptyList()
            val reservedBegins = HashSet<Long>(allSpans.size * 2)
            for (sp in allSpans) reservedBegins.add(sp.beginMs)
            for (track in tracks) reservedBegins.addAll(track.allBegins)
            for (sTrack in scriptTracks) reservedBegins.addAll(sTrack.allBegins)

            val maxSegLen = CjkLyricsHighlightPolicy.maxWordLength(language)

            fun isCjkTargetSpan(sp: SpanToken): Boolean {
                if (sp.coreText.isEmpty() || sp.endMs <= sp.beginMs) return false
                return CjkLyricsHighlightPolicy.isAllCjkTarget(sp.coreText, 0, sp.coreText.length, language) &&
                    !CjkLyricsHighlightPolicy.isL0Text(sp.coreText)
            }

            var pos = 0
            while (pos < mainSpans.size) {
                if (!isCjkTargetSpan(mainSpans[pos])) {
                    pos++
                    continue
                }
                var runEnd = pos
                while (runEnd + 1 < mainSpans.size) {
                    val prev = mainSpans[runEnd]
                    val next = mainSpans[runEnd + 1]
                    if (!isCjkTargetSpan(next)) break
                    if (next.hasLeadingSpaceBefore) break
                    if (prev.plainText.isNotEmpty() &&
                        (prev.plainText.last().isWhitespace() ||
                            CjkLyricsHighlightPolicy.isPunctuationCodePoint(prev.plainText.last().code))
                    ) {
                        break
                    }
                    if (next.plainText.isNotEmpty() &&
                        (next.plainText.first().isWhitespace() ||
                            CjkLyricsHighlightPolicy.isPunctuationCodePoint(next.plainText.first().code))
                    ) {
                        break
                    }
                    val gap = (next.beginMs - prev.endMs).toFloat()
                    if (gap > CjkLyricsHighlightPolicy.CJK_WORD_GAP_MS) break
                    runEnd++
                }

                val runCount = runEnd - pos + 1
                var hasAnyMultiCharSpan = false
                val runTextBuilder = StringBuilder()
                val spanStartOffset = IntArray(runCount)
                val spanEndOffset = IntArray(runCount)
                for (ri in 0 until runCount) {
                    val sp = mainSpans[pos + ri]
                    if (sp.coreText.length > 1) hasAnyMultiCharSpan = true
                    spanStartOffset[ri] = runTextBuilder.length
                    runTextBuilder.append(sp.coreText)
                    spanEndOffset[ri] = runTextBuilder.length
                }

                if (hasAnyMultiCharSpan) {
                    val runText = runTextBuilder.toString()
                    val softBreakAfter = if (runCount > 1 && runText.isNotEmpty()) {
                        var anyBreak = false
                        val flags = BooleanArray(runText.length)
                        for (ri in 0 until runCount - 1) {
                            val cur = mainSpans[pos + ri]
                            val nxt = mainSpans[pos + ri + 1]
                            if (CjkLyricsHighlightPolicy.shouldSoftBreak(
                                    prevBeginMs = cur.beginMs.toFloat(),
                                    prevEndMs = cur.endMs.toFloat(),
                                    nextBeginMs = nxt.beginMs.toFloat(),
                                    nextEndMs = nxt.endMs.toFloat(),
                                )
                            ) {
                                val bPos = spanEndOffset[ri] - 1
                                if (bPos in flags.indices) {
                                    flags[bPos] = true
                                    anyBreak = true
                                }
                            }
                        }
                        if (anyBreak) flags else null
                    } else {
                        null
                    }

                    val rawRanges = segmenter(runText, language, softBreakAfter)
                    val normalizedRanges = normalizeRangesByMaxLength(rawRanges, maxSegLen, language)

                    for (ri in 0 until runCount) {
                        val sp = mainSpans[pos + ri]
                        val sStart = spanStartOffset[ri]
                        val sEnd = spanEndOffset[ri]
                        val coreLen = sEnd - sStart
                        if (coreLen <= 1) continue

                        val chunkSizes = computeSplitChunkSizes(sStart, sEnd, normalizedRanges)
                        if (chunkSizes.size < 2) continue

                        val mainChunks = splitMainSpanText(sp.plainText, chunkSizes) ?: continue
                        val subRanges = allocateSubTimings(
                            beginMs = sp.beginMs,
                            endMs = sp.endMs,
                            weights = chunkSizes,
                            reservedBegins = reservedBegins,
                        ) ?: continue

                        // 校验该行所有 <translation type="replacement"> 脚本替换轨均具备可等分对齐的对应 span，
                        // 任一替换轨缺项或简繁字数不一致则整块跳过不拆，避免 setScript 后主词与发音 begin 错位。
                        val scriptReplacements = ArrayList<Pair<SpanToken, List<String>>>(scriptTracks.size)
                        if (scriptTracks.isNotEmpty()) {
                            var allScriptsSplittable = true
                            for (sTrack in scriptTracks) {
                                val scriptSpan = sTrack.mainSpansByBegin[sp.beginMs]
                                if (scriptSpan == null) {
                                    allScriptsSplittable = false
                                    break
                                }
                                val scriptChunks = splitMainSpanText(scriptSpan.plainText, chunkSizes)
                                if (scriptChunks == null || scriptChunks.size != chunkSizes.size) {
                                    allScriptsSplittable = false
                                    break
                                }
                                scriptReplacements.add(scriptSpan to scriptChunks)
                            }
                            if (!allScriptsSplittable) continue
                        }

                        // 收集该行所有发音轨道中与当前主词 begin 对齐的发音 span。
                        val matchingPronSpans = ArrayList<Pair<PronTrackLine, SpanToken>>(tracks.size)
                        for (track in tracks) {
                            track.mainSpansByBegin[sp.beginMs]?.let { pronSpan ->
                                matchingPronSpans.add(track to pronSpan)
                            }
                        }

                        if (hasTransliterations) {
                            if (tracks.isEmpty() || matchingPronSpans.size != tracks.size) continue
                            val pronReplacements = ArrayList<Pair<SpanToken, List<String>>>(matchingPronSpans.size)
                            var allTracksSplittable = true
                            for ((track, pronSpan) in matchingPronSpans) {
                                val pronChunks = splitPronunciationText(
                                    rawPronText = pronSpan.plainText,
                                    expectedCharCount = coreLen,
                                    chunkSizes = chunkSizes,
                                    language = language,
                                    trackLangTag = track.langTag,
                                )
                                if (pronChunks == null || pronChunks.size != chunkSizes.size) {
                                    allTracksSplittable = false
                                    break
                                }
                                pronReplacements.add(pronSpan to pronChunks)
                            }
                            if (!allTracksSplittable) continue

                            // 主词、脚本替换轨与所有发音轨道全部可安全拆分，正式登记原子替换并占用新 begin。
                            for (k in 1 until subRanges.size) {
                                reservedBegins.add(subRanges[k].first)
                            }
                            replacements.add(
                                TextReplacement(
                                    start = sp.tagStart,
                                    end = sp.tagEnd,
                                    replacement = buildSplitSpansXml(
                                        originalAttrsRaw = sp.attrsRaw,
                                        chunks = mainChunks,
                                        timings = subRanges,
                                        separatorBetweenSpans = "",
                                    ),
                                ),
                            )
                            for ((scriptSpan, scriptChunks) in scriptReplacements) {
                                replacements.add(
                                    TextReplacement(
                                        start = scriptSpan.tagStart,
                                        end = scriptSpan.tagEnd,
                                        replacement = buildSplitSpansXml(
                                            originalAttrsRaw = scriptSpan.attrsRaw,
                                            chunks = scriptChunks,
                                            timings = subRanges,
                                            separatorBetweenSpans = "",
                                        ),
                                    ),
                                )
                            }
                            for ((pronSpan, pronChunks) in pronReplacements) {
                                replacements.add(
                                    TextReplacement(
                                        start = pronSpan.tagStart,
                                        end = pronSpan.tagEnd,
                                        replacement = buildSplitSpansXml(
                                            originalAttrsRaw = pronSpan.attrsRaw,
                                            chunks = pronChunks,
                                            timings = subRanges,
                                            separatorBetweenSpans = " ",
                                        ),
                                    ),
                                )
                            }
                        } else if (language == CjkLyricsHighlightPolicy.LANGUAGE_CHINESE ||
                            language == CjkLyricsHighlightPolicy.LANGUAGE_KOREAN
                        ) {
                            // 无官方 <transliterations> 时（如三方在线发音覆盖），仅对中/韩错词块做主词与脚本替换轨同步拆分，
                            // 使主句时间轴与在线发音分配均与 CJK 分词一致。
                            for (k in 1 until subRanges.size) {
                                reservedBegins.add(subRanges[k].first)
                            }
                            replacements.add(
                                TextReplacement(
                                    start = sp.tagStart,
                                    end = sp.tagEnd,
                                    replacement = buildSplitSpansXml(
                                        originalAttrsRaw = sp.attrsRaw,
                                        chunks = mainChunks,
                                        timings = subRanges,
                                        separatorBetweenSpans = "",
                                    ),
                                ),
                            )
                            for ((scriptSpan, scriptChunks) in scriptReplacements) {
                                replacements.add(
                                    TextReplacement(
                                        start = scriptSpan.tagStart,
                                        end = scriptSpan.tagEnd,
                                        replacement = buildSplitSpansXml(
                                            originalAttrsRaw = scriptSpan.attrsRaw,
                                            chunks = scriptChunks,
                                            timings = subRanges,
                                            separatorBetweenSpans = "",
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }

                pos = runEnd + 1
            }
        }

        if (replacements.isEmpty()) return ttml
        replacements.sortByDescending { it.start }

        // 防御性去重叠校验，确保任意异常嵌套下绝不损坏 XML。
        var lastStart = Int.MAX_VALUE
        for (rep in replacements) {
            if (rep.end > lastStart || rep.start < 0 || rep.end > ttml.length || rep.start >= rep.end) {
                return ttml
            }
            lastStart = rep.start
        }

        val out = StringBuilder(ttml.length + replacements.size * 64)
        out.append(ttml)
        for (rep in replacements) {
            out.replace(rep.start, rep.end, rep.replacement)
        }
        return out.toString()
    }

    /**
     * 将发音文本 [rawPronText] 按 [expectedCharCount] 个字拆分成 [chunkSizes] 指定的发音分段。
     *
     * 支持：
     * 1. 空格分隔音节（如粤拼 `zoeng zok`、`naa ho oi min`，带空格普通话拼音/韩语罗马音）：直接 1:1 对齐；
     * 2. 普通话连写拼音（如 `xiàngzuó`、`nà kě'ài miàn`、`zuótiān`）：走完整标准普通话音节 DP 切分并保留原声调与撇号；
     * 3. 无法确定性对齐（如日语熟字训 `今日=kyou` 或异常词块）：返回 `null`，调用方保持原词块不拆。
     */
    internal fun splitPronunciationText(
        rawPronText: String,
        expectedCharCount: Int,
        chunkSizes: IntArray,
        language: Int,
        trackLangTag: String = "",
    ): List<String>? {
        if (expectedCharCount <= 1 || chunkSizes.size < 2 || chunkSizes.sum() != expectedCharCount) {
            return null
        }
        val leadingWsLen = rawPronText.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) return null else it }
        val trailingWsStart = rawPronText.indexOfLast { !it.isWhitespace() } + 1
        val leadingWs = rawPronText.substring(0, leadingWsLen)
        val trailingWs = rawPronText.substring(trailingWsStart)
        val trimmed = rawPronText.substring(leadingWsLen, trailingWsStart)
        if (trimmed.isEmpty()) return null

        // 提取首尾标点（保留在首/尾片上，不干扰音节计数）。
        var coreStart = 0
        var coreEnd = trimmed.length
        while (coreStart < coreEnd && isOuterPronPunct(trimmed[coreStart])) coreStart++
        while (coreEnd > coreStart && isOuterPronPunct(trimmed[coreEnd - 1])) coreEnd--
        if (coreEnd <= coreStart) return null
        val leadingPunct = trimmed.substring(0, coreStart)
        val trailingPunct = trimmed.substring(coreEnd)
        val body = trimmed.substring(coreStart, coreEnd)

        // 先按空白定位每个 token 在 body 中的精确区间。
        val wsSpans = ArrayList<IntRange>()
        var i = 0
        while (i < body.length) {
            while (i < body.length && body[i].isWhitespace()) i++
            if (i >= body.length) break
            val start = i
            while (i < body.length && !body[i].isWhitespace()) i++
            wsSpans.add(start until i)
        }
        if (wsSpans.isEmpty()) return null

        val syllableSpans: List<IntRange> = when {
            wsSpans.size == expectedCharCount -> wsSpans
            wsSpans.size < expectedCharCount &&
                language == CjkLyricsHighlightPolicy.LANGUAGE_CHINESE &&
                !trackLangTag.startsWith("yue", ignoreCase = true) &&
                !trackLangTag.contains("jyutping", ignoreCase = true) -> {
                splitMandarinPinyinSpans(body, wsSpans, expectedCharCount) ?: return null
            }
            else -> return null
        }

        if (syllableSpans.size != expectedCharCount) return null

        // 按 chunkSizes 切片并还原原始子串（保留原空格、隔音撇号、声调、大小写）。
        val result = ArrayList<String>(chunkSizes.size)
        var cursor = 0
        for (ci in chunkSizes.indices) {
            val size = chunkSizes[ci]
            val firstSpan = syllableSpans[cursor]
            val lastSpan = syllableSpans[cursor + size - 1]
            cursor += size
            val rawSlice = body.substring(firstSpan.first, lastSpan.last + 1)
            val decorated = buildString(rawSlice.length + 4) {
                if (ci == 0) {
                    append(leadingWs)
                    append(leadingPunct)
                }
                append(rawSlice)
                if (ci == chunkSizes.lastIndex) {
                    append(trailingPunct)
                    append(trailingWs)
                }
            }
            result.add(decorated)
        }
        return result
    }

    /**
     * 将 [body] 中由空白切出的 [wsSpans] 进一步按标准普通话拼音音节表做 DP 精确切分为 [targetCount] 个音节。
     * 每个返回区间均指向 [body] 内的原始字符索引，保留全部原始声调符号、大小写与 `ü`。
     */
    internal fun splitMandarinPinyinSpans(
        body: String,
        wsSpans: List<IntRange>,
        targetCount: Int,
    ): List<IntRange>? {
        if (wsSpans.isEmpty() || targetCount < wsSpans.size) return null

        // 第一步：把每个空白段按隔音符/连字符（' ’ -）拆成纯字母子段（每个子段至少 1 个音节）。
        val atomRuns = ArrayList<IntRange>(targetCount)
        for (ws in wsSpans) {
            var cur = ws.first
            val endExclusive = ws.last + 1
            while (cur < endExclusive) {
                while (cur < endExclusive && isPinyinDelimiter(body[cur])) cur++
                if (cur >= endExclusive) break
                val start = cur
                while (cur < endExclusive && !isPinyinDelimiter(body[cur])) cur++
                atomRuns.add(start until cur)
            }
        }
        if (atomRuns.isEmpty() || atomRuns.size > targetCount) return null
        if (atomRuns.size == targetCount) {
            // 隔音符切分后刚好等于目标字数，仍校验每段为合法拼音音节。
            for (run in atomRuns) {
                val folded = foldPinyinToken(body, run.first, run.last + 1) ?: return null
                if (folded.base.isEmpty() || folded.tonedCount > 1 || folded.base !in MANDARIN_PINYIN_SYLLABLES) {
                    return null
                }
            }
            return atomRuns
        }

        // 第二步：为每个纯字母子段枚举所有合法的 k 音节划分（k = 1..maxExtra+1）。
        val maxExtra = targetCount - atomRuns.size
        val runOptions = ArrayList<Map<Int, Pair<Int, List<IntRange>>>>(atomRuns.size)
        for (run in atomRuns) {
            val opts = enumeratePinyinRunSplits(body, run.first, run.last + 1, maxCount = maxExtra + 1)
            if (opts.isEmpty()) return null
            runOptions.add(opts)
        }

        // 第三步：跨子段 DP，选总音节数 == targetCount 且得分最高的唯一最优切分。
        val runCount = atomRuns.size
        val dpScore = Array(runCount + 1) { IntArray(targetCount + 1) { Int.MIN_VALUE } }
        val dpChoice = Array(runCount + 1) { IntArray(targetCount + 1) { -1 } }
        dpScore[0][0] = 0
        for (ri in 0 until runCount) {
            val opts = runOptions[ri]
            for (used in 0..targetCount) {
                val baseScore = dpScore[ri][used]
                if (baseScore == Int.MIN_VALUE) continue
                for ((k, scoreAndSpans) in opts) {
                    val nextUsed = used + k
                    if (nextUsed > targetCount) continue
                    val cand = baseScore + scoreAndSpans.first
                    if (cand > dpScore[ri + 1][nextUsed]) {
                        dpScore[ri + 1][nextUsed] = cand
                        dpChoice[ri + 1][nextUsed] = k
                    }
                }
            }
        }
        if (dpScore[runCount][targetCount] == Int.MIN_VALUE) return null

        val chosenCounts = IntArray(runCount)
        var rem = targetCount
        for (ri in runCount downTo 1) {
            val k = dpChoice[ri][rem]
            if (k <= 0) return null
            chosenCounts[ri - 1] = k
            rem -= k
        }
        if (rem != 0) return null

        val out = ArrayList<IntRange>(targetCount)
        for (ri in 0 until runCount) {
            val spans = runOptions[ri][chosenCounts[ri]]?.second ?: return null
            out.addAll(spans)
        }
        return if (out.size == targetCount) out else null
    }

    private data class FoldedPinyin(
        val base: String,
        val rawStarts: IntArray,
        val rawEnds: IntArray,
        val isToned: BooleanArray,
        val tonedCount: Int,
    )

    private fun foldPinyinToken(source: String, start: Int, endExclusive: Int): FoldedPinyin? {
        val len = endExclusive - start
        if (len <= 0) return null
        val sb = StringBuilder(len)
        val rawStarts = IntArray(len)
        val rawEnds = IntArray(len)
        val isToned = BooleanArray(len)
        var outLen = 0
        var tonedCount = 0
        var i = start
        while (i < endExclusive) {
            val ch = source[i]
            val charStart = i
            i++
            // 吸收后续组合附加音标（NFD 形式如 u + U+0308 + U+0304）。
            var hasDiaeresis = false
            var hasToneMark = false
            while (i < endExclusive && Character.getType(source[i]) == Character.NON_SPACING_MARK.toInt()) {
                val mark = source[i]
                if (mark == '\u0308') hasDiaeresis = true else hasToneMark = true
                i++
            }
            val foldedPair = foldSinglePinyinChar(ch, hasDiaeresis, hasToneMark) ?: return null
            val baseChar = foldedPair.first
            val toned = foldedPair.second
            sb.append(baseChar)
            rawStarts[outLen] = charStart
            rawEnds[outLen] = i
            isToned[outLen] = toned
            if (toned) tonedCount++
            outLen++
        }
        if (outLen == 0) return null
        return FoldedPinyin(
            base = sb.toString(),
            rawStarts = rawStarts.copyOf(outLen),
            rawEnds = rawEnds.copyOf(outLen),
            isToned = isToned.copyOf(outLen),
            tonedCount = tonedCount,
        )
    }

    private fun foldSinglePinyinChar(ch: Char, combiningDiaeresis: Boolean, combiningTone: Boolean): Pair<Char, Boolean>? {
        val direct: Pair<Char, Boolean>? = when (ch) {
            'ā', 'á', 'ǎ', 'à', 'Ā', 'Á', 'Ǎ', 'À' -> 'a' to true
            'ē', 'é', 'ě', 'è', 'Ē', 'É', 'Ě', 'È' -> 'e' to true
            'ī', 'í', 'ǐ', 'ì', 'Ī', 'Í', 'Ǐ', 'Ì' -> 'i' to true
            'ō', 'ó', 'ǒ', 'ò', 'Ō', 'Ó', 'Ǒ', 'Ò' -> 'o' to true
            'ū', 'ú', 'ǔ', 'ù', 'Ū', 'Ú', 'Ǔ', 'Ù' -> 'u' to true
            'ǖ', 'ǘ', 'ǚ', 'ǜ', 'Ǖ', 'Ǘ', 'Ǚ', 'Ǜ' -> 'v' to true
            'ü', 'Ü' -> 'v' to combiningTone
            'ń', 'ň', 'ǹ', 'Ń', 'Ň', 'Ǹ' -> 'n' to true
            'ḿ', 'Ḿ' -> 'm' to true
            else -> null
        }
        if (direct != null) return direct
        val lower = ch.lowercaseChar()
        if (lower in 'a'..'z') {
            val base = if (lower == 'u' && combiningDiaeresis) 'v' else lower
            return base to combiningTone
        }
        // 兼容其他组合字符（先做 NFD 再取基础字母）。
        val nfd = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
        val first = nfd.firstOrNull()?.lowercaseChar() ?: return null
        if (first !in 'a'..'z') return null
        var hasDia = combiningDiaeresis
        var hasTone = combiningTone
        for (k in 1 until nfd.length) {
            if (nfd[k] == '\u0308') hasDia = true else hasTone = true
        }
        val base = if (first == 'u' && hasDia) 'v' else first
        return base to hasTone
    }

    /**
     * 对单个纯字母拼音串做 DP，返回 `音节数 k -> (最优分, 各音节原始区间)`。
     * 约束：
     * - 每个切片必须命中标准普通话拼音音节表；
     * - 每个切片内至多包含 1 个带声调字母；
     * - 优先声母开头音节（符合 GB/T 16159 无隔音符连写规则）与带声调音节。
     */
    private fun enumeratePinyinRunSplits(
        source: String,
        start: Int,
        endExclusive: Int,
        maxCount: Int,
    ): Map<Int, Pair<Int, List<IntRange>>> {
        val folded = foldPinyinToken(source, start, endExclusive) ?: return emptyMap()
        val s = folded.base
        val n = s.length
        if (n == 0) return emptyMap()
        val capK = minOf(maxCount, n)

        val prefixTones = IntArray(n + 1)
        for (i in 0 until n) {
            prefixTones[i + 1] = prefixTones[i] + if (folded.isToned[i]) 1 else 0
        }

        // dp[pos][k] = 最高分；prevPos[pos][k] = 上一段起点
        val dp = Array(n + 1) { IntArray(capK + 1) { Int.MIN_VALUE } }
        val prevPos = Array(n + 1) { IntArray(capK + 1) { -1 } }
        dp[0][0] = 0

        for (i in 0 until n) {
            val maxEnd = minOf(n, i + 6)
            for (j in i + 1..maxEnd) {
                val tonesInSlice = prefixTones[j] - prefixTones[i]
                if (tonesInSlice > 1) break
                val slice = s.substring(i, j)
                val valid = if (slice in MANDARIN_PINYIN_SYLLABLES) {
                    true
                } else if (tonesInSlice == 1 && slice in TONED_INTERJECTION_SYLLABLES) {
                    true
                } else {
                    false
                }
                if (!valid) continue

                // 评分：有声母的非首音节 +6（GB/T 16159 规定连写零声母应加隔音符），带声调 +3，轻声常见字 +1。
                var sliceScore = 0
                if (i > 0 && slice[0] !in ZERO_INITIAL_VOWELS) sliceScore += 6
                if (tonesInSlice == 1) {
                    sliceScore += 3
                } else if (slice in COMMON_NEUTRAL_SYLLABLES) {
                    sliceScore += 1
                }

                for (k in 0 until capK) {
                    val base = dp[i][k]
                    if (base == Int.MIN_VALUE) continue
                    val cand = base + sliceScore
                    if (cand > dp[j][k + 1]) {
                        dp[j][k + 1] = cand
                        prevPos[j][k + 1] = i
                    }
                }
            }
        }

        val result = LinkedHashMap<Int, Pair<Int, List<IntRange>>>()
        for (k in 1..capK) {
            if (dp[n][k] == Int.MIN_VALUE) continue
            val spans = ArrayList<IntRange>(k)
            var cur = n
            var rem = k
            while (rem > 0) {
                val p = prevPos[cur][rem]
                if (p < 0) break
                spans.add(folded.rawStarts[p] until folded.rawEnds[cur - 1])
                cur = p
                rem--
            }
            if (rem == 0 && cur == 0) {
                spans.reverse()
                result[k] = dp[n][k] to spans
            }
        }
        return result
    }

    private fun normalizeRangesByMaxLength(
        rawRanges: List<IntRange>,
        maxSegLen: Int,
        language: Int,
    ): List<IntRange> {
        val out = ArrayList<IntRange>(rawRanges.size)
        for (r in rawRanges) {
            val len = r.last - r.first + 1
            if (len <= maxSegLen) {
                out.add(r)
            } else if (language == CjkLyricsHighlightPolicy.LANGUAGE_CHINESE) {
                for (c in r.first..r.last) out.add(c..c)
            } else {
                var cur = r.first
                while (cur <= r.last) {
                    val end = minOf(r.last, cur + maxSegLen - 1)
                    out.add(cur..end)
                    cur = end + 1
                }
            }
        }
        return out
    }

    private fun computeSplitChunkSizes(
        spanStart: Int,
        spanEndExclusive: Int,
        wordRanges: List<IntRange>,
    ): IntArray {
        val sizes = ArrayList<Int>(4)
        var covered = spanStart
        for (r in wordRanges) {
            if (r.last < spanStart) continue
            if (r.first >= spanEndExclusive) break
            val segStart = maxOf(spanStart, r.first)
            val segEnd = minOf(spanEndExclusive, r.last + 1)
            if (segStart > covered) {
                sizes.add(segStart - covered)
            }
            if (segEnd > segStart) {
                sizes.add(segEnd - segStart)
                covered = segEnd
            }
        }
        if (covered < spanEndExclusive) {
            sizes.add(spanEndExclusive - covered)
        }
        return if (sizes.size >= 2 && sizes.sum() == spanEndExclusive - spanStart) {
            sizes.toIntArray()
        } else {
            IntArray(0)
        }
    }

    /**
     * 按核心字符数 [chunkSizes] 切分主词纯文本，保留首部空白/标点在首片、尾部空白/标点在尾片。
     */
    internal fun splitMainSpanText(plainText: String, chunkSizes: IntArray): List<String>? {
        val coreOffsets = ArrayList<IntRange>(plainText.length)
        var i = 0
        while (i < plainText.length) {
            val cp = Character.codePointAt(plainText, i)
            val cc = Character.charCount(cp)
            if (!Character.isWhitespace(cp) && !CjkLyricsHighlightPolicy.isPunctuationCodePoint(cp)) {
                coreOffsets.add(i until (i + cc))
            }
            i += cc
        }
        if (coreOffsets.size != chunkSizes.sum()) return null

        val result = ArrayList<String>(chunkSizes.size)
        var coreCursor = 0
        var prevEnd = 0
        for (ci in chunkSizes.indices) {
            val count = chunkSizes[ci]
            val lastCore = coreOffsets[coreCursor + count - 1]
            coreCursor += count
            val sliceStart = if (ci == 0) 0 else prevEnd
            val sliceEnd = if (ci == chunkSizes.lastIndex) plainText.length else lastCore.last + 1
            result.add(plainText.substring(sliceStart, sliceEnd))
            prevEnd = sliceEnd
        }
        return result
    }

    /**
     * 按权重分配严格递增且不与 [reservedBegins] 碰撞的子区间 `[beginMs, endMs]`。
     */
    internal fun allocateSubTimings(
        beginMs: Long,
        endMs: Long,
        weights: IntArray,
        reservedBegins: Set<Long>,
    ): List<Pair<Long, Long>>? {
        val k = weights.size
        val dur = endMs - beginMs
        if (k < 2 || dur < k) return null
        val totalWeight = weights.sum()
        if (totalWeight <= 0) return null

        val boundaries = LongArray(k + 1)
        boundaries[0] = beginMs
        boundaries[k] = endMs
        var accWeight = 0
        for (i in 1 until k) {
            accWeight += weights[i - 1]
            val ideal = beginMs + (dur.toDouble() * accWeight / totalWeight).roundToLong()
            val minAllowed = boundaries[i - 1] + 1L
            val maxAllowed = endMs - (k - i).toLong()
            var candidate = ideal.coerceIn(minAllowed, maxAllowed)
            if (candidate in reservedBegins) {
                var resolved: Long? = null
                var delta = 1L
                while (candidate - delta >= minAllowed || candidate + delta <= maxAllowed) {
                    if (candidate + delta <= maxAllowed && (candidate + delta) !in reservedBegins) {
                        resolved = candidate + delta
                        break
                    }
                    if (candidate - delta >= minAllowed && (candidate - delta) !in reservedBegins) {
                        resolved = candidate - delta
                        break
                    }
                    delta++
                }
                candidate = resolved ?: return null
            }
            boundaries[i] = candidate
        }

        val out = ArrayList<Pair<Long, Long>>(k)
        for (i in 0 until k) {
            if (boundaries[i + 1] <= boundaries[i]) return null
            out.add(boundaries[i] to boundaries[i + 1])
        }
        return out
    }

    private fun buildSplitSpansXml(
        originalAttrsRaw: String,
        chunks: List<String>,
        timings: List<Pair<Long, Long>>,
        separatorBetweenSpans: String,
    ): String {
        val sb = StringBuilder(chunks.size * 48)
        for (i in chunks.indices) {
            if (i > 0 && separatorBetweenSpans.isNotEmpty()) {
                sb.append(separatorBetweenSpans)
            }
            val (b, e) = timings[i]
            val attrs = rewriteSpanTimingAttrs(originalAttrsRaw, b, e)
            sb.append("<span").append(attrs).append('>')
            sb.append(escapeXml(chunks[i]))
            sb.append("</span>")
        }
        return sb.toString()
    }

    internal fun formatTtmlTimestamp(milliseconds: Long): String {
        val total = milliseconds.coerceAtLeast(0L)
        val millis = total % 1_000L
        val totalSeconds = total / 1_000L
        if (totalSeconds < 60L) {
            return String.format(Locale.US, "%d.%03d", totalSeconds, millis)
        }
        val seconds = totalSeconds % 60L
        val totalMinutes = totalSeconds / 60L
        if (totalMinutes < 60L) {
            return String.format(Locale.US, "%d:%02d.%03d", totalMinutes, seconds, millis)
        }
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return String.format(Locale.US, "%d:%02d:%02d.%03d", hours, minutes, seconds, millis)
    }

    private fun rewriteSpanTimingAttrs(originalAttrsRaw: String, beginMs: Long, endMs: Long): String {
        val beginStr = formatTtmlTimestamp(beginMs)
        val endStr = formatTtmlTimestamp(endMs)
        var attrs = BEGIN_ATTR_REGEX.find(originalAttrsRaw)?.let { m ->
            originalAttrsRaw.replaceRange(m.range, "${m.groupValues[1]}\"$beginStr\"")
        } ?: originalAttrsRaw
        attrs = END_ATTR_REGEX.find(attrs)?.let { m ->
            attrs.replaceRange(m.range, "${m.groupValues[1]}\"$endStr\"")
        } ?: attrs
        return attrs
    }

    private fun extractLeafTimedSpans(ttml: String, rangeStart: Int, rangeEnd: Int): List<SpanToken> {
        val slice = ttml.substring(rangeStart, rangeEnd)
        data class OpenSpan(
            val absStart: Int,
            val absContentStart: Int,
            val attrsRaw: String,
            val isBg: Boolean,
            val isAnnotation: Boolean,
            var hasNestedSpan: Boolean = false,
        )

        val stack = ArrayList<OpenSpan>(4)
        val result = ArrayList<SpanToken>(16)
        var bgDepth = 0
        var annotDepth = 0
        var prevMainSpanEnd = rangeStart

        for (match in SPAN_TAG_REGEX.findAll(slice)) {
            val isClosing = match.groupValues[1] == "/"
            val attrsRaw = match.groupValues[2]
            val isSelfClosing = !isClosing && attrsRaw.trimEnd().endsWith("/")
            val absStart = rangeStart + match.range.first
            val absEnd = rangeStart + match.range.last + 1

            if (isSelfClosing) {
                stack.lastOrNull()?.hasNestedSpan = true
                continue
            }

            if (!isClosing) {
                stack.lastOrNull()?.hasNestedSpan = true
                val attrs = parseAttributes(attrsRaw)
                val role = (attrs["ttm:role"] ?: attrs["role"]).orEmpty().trim()
                val isBg = role.equals("x-bg", ignoreCase = true)
                val isAnnot = role.equals("x-translation", ignoreCase = true) ||
                    role.equals("x-roman", ignoreCase = true)
                if (isBg) bgDepth++
                if (isAnnot) annotDepth++
                stack.add(
                    OpenSpan(
                        absStart = absStart,
                        absContentStart = absEnd,
                        attrsRaw = attrsRaw,
                        isBg = isBg,
                        isAnnotation = isAnnot,
                    ),
                )
            } else {
                val open = if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else continue
                val wasInsideBg = bgDepth > 0
                val wasInsideAnnot = annotDepth > 0
                if (open.isBg) bgDepth--
                if (open.isAnnotation) annotDepth--
                if (open.isBg || open.isAnnotation || wasInsideAnnot || open.hasNestedSpan) continue

                val attrs = parseAttributes(open.attrsRaw)
                val beginMs = parseTtmlTimeMs(attrs["begin"]) ?: continue
                val endMs = parseTtmlTimeMs(attrs["end"]) ?: continue
                if (endMs <= beginMs) continue

                val innerRaw = ttml.substring(open.absContentStart, absStart)
                // 含内嵌标签（如 <b>）时保守跳过，避免拆断内联标签。
                if ('<' in innerRaw) continue
                val plain = unescapeXml(innerRaw)
                val core = AppleLyricsCjkHighlightEngine.extractCoreChars(plain)
                val between = if (!wasInsideBg && open.absStart > prevMainSpanEnd) {
                    ttml.substring(prevMainSpanEnd, open.absStart)
                } else {
                    ""
                }
                // 忽略格式化 XML 的换行缩进，仅将同行真实空格或标点视为词间分隔。
                val hasSpaceBefore = between.any { CjkLyricsHighlightPolicy.isPunctuationCodePoint(it.code) } ||
                    ('\n' !in between && '\r' !in between && between.any { it.isWhitespace() })
                result.add(
                    SpanToken(
                        tagStart = open.absStart,
                        tagEnd = absEnd,
                        attrsRaw = open.attrsRaw,
                        innerRaw = innerRaw,
                        plainText = plain,
                        coreText = core,
                        beginMs = beginMs,
                        endMs = endMs,
                        isBackground = wasInsideBg,
                        hasLeadingSpaceBefore = hasSpaceBefore,
                    ),
                )
                if (!wasInsideBg) {
                    prevMainSpanEnd = absEnd
                }
            }
        }
        return result
    }

    internal fun parseTtmlTimeMs(raw: String?): Long? {
        val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val cleaned = if (value.endsWith("s", ignoreCase = true) && !value.endsWith("ms", ignoreCase = true)) {
            value.dropLast(1)
        } else if (value.endsWith("ms", ignoreCase = true)) {
            return value.dropLast(2).toDoubleOrNull()?.roundToLong()
        } else {
            value
        }
        val parts = cleaned.split(':')
        val seconds = when (parts.size) {
            1 -> parts[0].toDoubleOrNull()
            2 -> parts[0].toLongOrNull()?.times(60.0)
                ?.plus(parts[1].toDoubleOrNull() ?: return null)
            3 -> parts[0].toLongOrNull()?.times(3_600.0)
                ?.plus((parts[1].toLongOrNull() ?: return null) * 60.0)
                ?.plus(parts[2].toDoubleOrNull() ?: return null)
            else -> null
        } ?: return null
        if (!seconds.isFinite() || seconds < 0.0) return null
        return (seconds * 1_000.0).roundToLong()
    }

    private fun parseAttributes(attrsRaw: String): Map<String, String> {
        if (attrsRaw.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>(4)
        for (m in ATTR_REGEX.findAll(attrsRaw)) {
            val key = m.groupValues[1]
            val value = m.groups[2]?.value ?: m.groups[3]?.value ?: ""
            map[key] = value
        }
        return map
    }

    private fun unescapeXml(raw: String): String {
        if ('&' !in raw) return raw
        return raw
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
    }

    private fun escapeXml(text: String): String = buildString(text.length + 8) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }

    private fun isOuterPronPunct(ch: Char): Boolean =
        ch !in setOf('\'', '’') && CjkLyricsHighlightPolicy.isPunctuationCodePoint(ch.code)

    private fun isPinyinDelimiter(ch: Char): Boolean =
        ch == '\'' || ch == '’' || ch == '-' || ch == '·' || ch == '・' || ch == '/'

    private val ZERO_INITIAL_VOWELS: Set<Char> = hashSetOf('a', 'e', 'o')

    private val COMMON_NEUTRAL_SYLLABLES: Set<String> = hashSetOf(
        "de", "le", "zhe", "guo", "men", "me", "ne", "ma", "ba", "a", "ya", "wa", "na", "la",
        "zi", "tou", "ge", "bu", "yi",
    )

    private val TONED_INTERJECTION_SYLLABLES: Set<String> = hashSetOf("m", "n", "ng", "hm", "hng")

    /** 完整现代汉语拼音合法音节表（含 `ü -> v` 与 `er`），用于普通话连写拼音的确定性 DP 切分。 */
    private val MANDARIN_PINYIN_SYLLABLES: Set<String> = hashSetOf(
        // 零声母
        "a", "ai", "an", "ang", "ao", "e", "ei", "en", "eng", "er", "o", "ou",
        // b
        "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
        // p
        "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
        // m
        "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
        // f
        "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
        // d
        "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
        // t
        "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
        // n
        "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ni", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve",
        // l
        "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lun", "luo", "lv", "lve",
        // g
        "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        // k
        "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
        // h
        "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
        // j
        "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
        // q
        "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
        // x
        "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
        // zh
        "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo",
        // ch
        "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo",
        // sh
        "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo",
        // r
        "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
        // z
        "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
        // c
        "ca", "cai", "can", "cang", "cao", "ce", "cei", "cen", "ceng", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
        // s
        "sa", "sai", "san", "sang", "sao", "se", "sei", "sen", "seng", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
        // y
        "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
        // w
        "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
    )
}
