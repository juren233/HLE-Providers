/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import kotlin.math.abs

/**
 * Apple Music 歌词页的纯 Kotlin CJK 词级高光规划、逐帧求值与 Flexbox 遮罩亮度采样引擎。
 *
 * 与锁屏 Standby 共用 [CjkLyricsHighlightPolicy] 的分词、软断句、阈值、缩放、弹性避让与
 * 空间退光规则；不依赖 Android View，可直接做完整单元测试。
 */
internal object AppleLyricsCjkHighlightEngine {

    /** Apple Music `FullWidthAlphaGradientFlexboxLayout` 前景遮罩亮/暗 alpha（`#F0FFFFFF` / `#2EFFFFFF`）。 */
    const val APPLE_FG_SUNG_ALPHA = 240f
    const val APPLE_FG_UNSUNG_ALPHA = 46f

    private val HTML_TAG_REGEX = Regex("<[^>]+>")

    /** 原生逐词时间轴条目（从 Apple Music `LyricsWordNative` 抽取）。 */
    data class TimedWord(
        val text: String,
        val beginMs: Float,
        val endMs: Float,
        val isWhitespace: Boolean = false,
    )

    /** 单个前景 `CustomTextView` 槽位的静止几何快照（坐标相对于 `karaoke_line_flexbox`）。 */
    data class WordViewSlot(
        val slotIndex: Int,
        val text: String,
        val restLeft: Float,
        val restRight: Float,
        val restTop: Float,
        val restBottom: Float,
    ) {
        val width: Float get() = (restRight - restLeft).coerceAtLeast(0f)
        val centerX: Float get() = (restLeft + restRight) * 0.5f
        val centerY: Float get() = (restTop + restBottom) * 0.5f
        val height: Float get() = (restBottom - restTop).coerceAtLeast(1f)
    }

    /** 单个视觉折行内可参与水平避让的跨度（可能是强化 CJK 词，也可能是普通槽位）。 */
    data class VisualSpan(
        val slotIndices: IntArray,
        val slotBeginMs: FloatArray,
        val slotEndMs: FloatArray,
        val restLeft: Float,
        val restRight: Float,
        val emphasizedCjk: Boolean,
        val peakScale: Float,
        val wordBeginMs: Float,
        val wordEndMs: Float,
        val fadeStartMs: Float,
        val fadeEndMs: Float,
    ) {
        val width: Float get() = (restRight - restLeft).coerceAtLeast(0f)
        val centerX: Float get() = (restLeft + restRight) * 0.5f
    }

    data class VisualLinePlan(
        val spans: List<VisualSpan>,
        val isRtl: Boolean,
        val hasEmphasizedCjk: Boolean,
    )

    data class LineHighlightPlan(
        val language: Int,
        val slots: List<WordViewSlot>,
        val visualLines: List<VisualLinePlan>,
        val availableLeft: Float,
        val availableRight: Float,
        val isRtl: Boolean,
        val firstBeginMs: Float,
        val lastEndMs: Float,
        val hasEmphasizedCjk: Boolean,
    )

    /** 单个槽位当前帧的计算结果。 */
    data class SlotFrameState(
        val slotIndex: Int,
        val emphasizedCjk: Boolean,
        val scale: Float,
        val translationX: Float,
        val glowFactor: Float,
        val glowAlpha: Int,
        val runBeginMs: Float,
        val runEndMs: Float,
        val runFadeStartMs: Float,
        val runFadeEndMs: Float,
        val runDstLeft: Float,
        val runDstRight: Float,
        val isFirstInRun: Boolean,
        val isLastInRun: Boolean,
        val isRtl: Boolean,
    )

    data class LineFrameEvaluation(
        val anyActiveTransformOrGlow: Boolean,
        val slots: Array<SlotFrameState?>,
    )

    /** 清理 TTML `getHtmlLineText()` 中的 HTML 标签与实体。 */
    fun cleanHtmlText(text: String): String {
        if (text.isEmpty()) return ""
        return text
            .replace(HTML_TAG_REGEX, "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
    }

    /** 去除空白与标点，提取用于核心词匹配和 CJK 判定的有效字符序列。 */
    fun extractCoreChars(text: String): String {
        if (text.isEmpty()) return ""
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val charCount = Character.charCount(cp)
            if (!Character.isWhitespace(cp) && !CjkLyricsHighlightPolicy.isPunctuationCodePoint(cp)) {
                out.appendCodePoint(cp)
            }
            i += charCount
        }
        return out.toString()
    }

    /**
     * 基于一行原生逐词时间轴与 `karaoke_line_flexbox` 内的前景词槽位构建 CJK 词级高光计划。
     *
     * 兼容 Apple Music `kka.Z`/`kka.u0` 的真实视图结构：
     * - `LyricsWordNative.isWhitespace()` 可能包含标点符号且被 `kka.Z` 拼入 `CustomTextView`；
     * - `kka.u0` 会把尾随标点与前一个 CJK 字合并到同一个 `CustomTextView`（如 `"爱，"`）；
     * - 优先按全部非空白字符 1:1 对齐；若标点/符号有细微差异，自动回退到去标点核心字符对齐。
     */
    fun buildLinePlan(
        timedWords: List<TimedWord>,
        slots: List<WordViewSlot>,
        availableLeft: Float,
        availableRight: Float,
        isRtl: Boolean = false,
        leaveMs: Float? = null,
        lineSwitchStartMs: Float? = null,
        leaveLeadMs: Float = CjkLyricsHighlightPolicy.TRAIL_LEAVE_MARGIN_MS,
        segmenter: (String, Int, BooleanArray?) -> List<IntRange> = CjkLyricsHighlightPolicy::segmentCjkRanges,
    ): LineHighlightPlan? {
        if (timedWords.isEmpty() || slots.isEmpty()) return null

        data class TimedChar(val ch: Char, val beginMs: Float, val endMs: Float)

        // 1) 将原生逐词时间轴展开为逐字符时间轴（保留带非空白文本的标点/0ms 锚点，避免标点错位）。
        val allTimedChars = ArrayList<TimedChar>(slots.size * 2)
        val coreTimedChars = ArrayList<TimedChar>(slots.size * 2)
        var lastAnchorMs = 0f
        for (word in timedWords) {
            val cleaned = cleanHtmlText(word.text)
            val nonWs = cleaned.filter { !it.isWhitespace() }
            if (nonWs.isEmpty()) continue
            val hasSpan = word.endMs > word.beginMs
            val start = if (hasSpan) word.beginMs else if (word.beginMs > 0f) word.beginMs else lastAnchorMs
            val end = if (hasSpan) word.endMs else start
            if (end > lastAnchorMs) lastAnchorMs = end
            val dur = (end - start).coerceAtLeast(0f)
            val step = if (dur > 0f) dur / nonWs.length else 0f
            for (i in nonWs.indices) {
                val c = nonWs[i]
                val cb = start + step * i
                val ce = start + step * (i + 1)
                val tc = TimedChar(c, cb, ce)
                allTimedChars += tc
                if (!CjkLyricsHighlightPolicy.isPunctuationCodePoint(c.code)) {
                    coreTimedChars += tc
                }
            }
        }
        if (allTimedChars.isEmpty() && coreTimedChars.isEmpty()) return null

        // 2) 为每个前景 CustomTextView 槽位准备非空白文本与去标点核心文本。
        val slotTextClean = Array(slots.size) { idx ->
            cleanHtmlText(slots[idx].text).filter { !it.isWhitespace() }
        }
        val slotCoreText = Array(slots.size) { idx ->
            extractCoreChars(slotTextClean[idx])
        }
        val totalSlotNonWs = slotTextClean.sumOf { it.length }
        val totalSlotCore = slotCoreText.sumOf { it.length }
        if (totalSlotCore == 0) return null

        val combinedCoreText = buildString(totalSlotCore) {
            for (s in slotCoreText) append(s)
        }
        val language = CjkLyricsHighlightPolicy.detectLineCjkLanguage(combinedCoreText) ?: return null

        // 选择字符对齐轨道：优先完整非空白 1:1 对齐；若有标点/实体差异则退回核心字符对齐。
        val useCoreAlignment: Boolean
        val alignedChars: List<TimedChar>
        val alignedSlotTexts: Array<String>
        when {
            totalSlotNonWs > 0 && totalSlotNonWs == allTimedChars.size -> {
                useCoreAlignment = false
                alignedChars = allTimedChars
                alignedSlotTexts = slotTextClean
            }
            totalSlotCore == coreTimedChars.size -> {
                useCoreAlignment = true
                alignedChars = coreTimedChars
                alignedSlotTexts = slotCoreText
            }
            else -> return null
        }

        val slotBeginMs = FloatArray(slots.size)
        val slotEndMs = FloatArray(slots.size)
        val slotMaxCharDurMs = FloatArray(slots.size)
        var cursor = 0
        for (idx in slots.indices) {
            val token = alignedSlotTexts[idx]
            if (token.isEmpty()) {
                val fallbackTime = if (cursor < alignedChars.size) {
                    alignedChars[cursor].beginMs
                } else {
                    alignedChars.last().endMs
                }
                slotBeginMs[idx] = fallbackTime
                slotEndMs[idx] = fallbackTime
                slotMaxCharDurMs[idx] = 0f
                continue
            }
            val endCursor = cursor + token.length
            var firstTimedBegin = Float.POSITIVE_INFINITY
            var lastTimedEnd = Float.NEGATIVE_INFINITY
            var maxDur = 0f
            for (c in cursor until endCursor) {
                val tc = alignedChars[c]
                // 混合槽位（如 "爱，"）取有效唱音字符的时间边界，不被 0ms 标点污染起止或单字时长。
                val isPunct = !useCoreAlignment && CjkLyricsHighlightPolicy.isPunctuationCodePoint(tc.ch.code)
                if (!isPunct && tc.endMs > tc.beginMs) {
                    if (tc.beginMs < firstTimedBegin) firstTimedBegin = tc.beginMs
                    if (tc.endMs > lastTimedEnd) lastTimedEnd = tc.endMs
                    val d = tc.endMs - tc.beginMs
                    if (d > maxDur) maxDur = d
                }
            }
            if (firstTimedBegin.isFinite() && lastTimedEnd.isFinite()) {
                slotBeginMs[idx] = firstTimedBegin
                slotEndMs[idx] = lastTimedEnd
                slotMaxCharDurMs[idx] = maxDur
            } else {
                val first = alignedChars[cursor]
                val last = alignedChars[endCursor - 1]
                slotBeginMs[idx] = first.beginMs
                slotEndMs[idx] = last.endMs
                slotMaxCharDurMs[idx] = (last.endMs - first.beginMs).coerceAtLeast(0f)
            }
            cursor = endCursor
        }

        // 3) 按垂直中心将槽位分组为视觉折行（与 FlexboxLayout 折行严格对应）。
        val lineGroups = ArrayList<ArrayList<Int>>()
        val lineAnchorY = ArrayList<Float>()
        val lineAnchorH = ArrayList<Float>()
        for (idx in slots.indices) {
            val slot = slots[idx]
            if (slotTextClean[idx].isEmpty()) continue
            var matchedLine = -1
            for (li in lineGroups.indices) {
                val threshold = maxOf(lineAnchorH[li] * 0.55f, slot.height * 0.55f, 12f)
                if (abs(slot.centerY - lineAnchorY[li]) <= threshold) {
                    matchedLine = li
                    break
                }
            }
            if (matchedLine < 0) {
                lineGroups += arrayListOf(idx)
                lineAnchorY += slot.centerY
                lineAnchorH += slot.height
            } else {
                val group = lineGroups[matchedLine]
                val prevCount = group.size
                group += idx
                lineAnchorY[matchedLine] = (lineAnchorY[matchedLine] * prevCount + slot.centerY) / (prevCount + 1)
                lineAnchorH[matchedLine] = maxOf(lineAnchorH[matchedLine], slot.height)
            }
        }
        if (lineGroups.isEmpty()) return null

        val maxSegLen = CjkLyricsHighlightPolicy.maxWordLength(language)
        val visualLines = ArrayList<VisualLinePlan>(lineGroups.size)
        var anyEmphasized = false
        var firstBegin = Float.POSITIVE_INFINITY
        var lastEnd = Float.NEGATIVE_INFINITY

        fun isCjkTargetSlot(slotIdx: Int): Boolean {
            val core = slotCoreText[slotIdx]
            if (core.isEmpty()) return false
            if (slotEndMs[slotIdx] <= slotBeginMs[slotIdx]) return false
            return CjkLyricsHighlightPolicy.isAllCjkTarget(core, 0, core.length, language) &&
                !CjkLyricsHighlightPolicy.isL0Text(core)
        }

        for (group in lineGroups) {
            val spans = ArrayList<VisualSpan>(group.size)
            var pos = 0
            while (pos < group.size) {
                val sIdx = group[pos]
                if (!isCjkTargetSlot(sIdx)) {
                    val slot = slots[sIdx]
                    spans += VisualSpan(
                        slotIndices = intArrayOf(sIdx),
                        slotBeginMs = floatArrayOf(slotBeginMs[sIdx]),
                        slotEndMs = floatArrayOf(slotEndMs[sIdx]),
                        restLeft = slot.restLeft,
                        restRight = slot.restRight,
                        emphasizedCjk = false,
                        peakScale = 1f,
                        wordBeginMs = slotBeginMs[sIdx],
                        wordEndMs = slotEndMs[sIdx],
                        fadeStartMs = slotEndMs[sIdx],
                        fadeEndMs = slotEndMs[sIdx],
                    )
                    pos++
                    continue
                }

                // 收集同行连续且时间间隔 <= 160ms 的 CJK 槽位段；若前槽位带尾随标点（如 "爱，"），在此处截断词段。
                var runEnd = pos
                while (runEnd + 1 < group.size) {
                    val prevSlotIdx = group[runEnd]
                    val prevRaw = slotTextClean[prevSlotIdx]
                    if (prevRaw.isNotEmpty() &&
                        CjkLyricsHighlightPolicy.isPunctuationCodePoint(prevRaw.last().code)
                    ) {
                        break
                    }
                    val nextSlotIdx = group[runEnd + 1]
                    if (!isCjkTargetSlot(nextSlotIdx)) break
                    val nextRaw = slotTextClean[nextSlotIdx]
                    if (nextRaw.isNotEmpty() &&
                        CjkLyricsHighlightPolicy.isPunctuationCodePoint(nextRaw.first().code)
                    ) {
                        break
                    }
                    val gap = slotBeginMs[nextSlotIdx] - slotEndMs[prevSlotIdx]
                    if (gap > CjkLyricsHighlightPolicy.CJK_WORD_GAP_MS) break
                    runEnd++
                }

                val runSlotCount = runEnd - pos + 1
                val runTextBuilder = StringBuilder()
                val slotEndOffsets = IntArray(runSlotCount)
                for (ri in 0 until runSlotCount) {
                    runTextBuilder.append(slotCoreText[group[pos + ri]])
                    slotEndOffsets[ri] = runTextBuilder.length
                }
                val runText = runTextBuilder.toString()

                val softBreakAfter = if (runSlotCount > 1 && runText.isNotEmpty()) {
                    var anyBreak = false
                    val flags = BooleanArray(runText.length)
                    for (ri in 0 until runSlotCount - 1) {
                        val curIdx = group[pos + ri]
                        val nxtIdx = group[pos + ri + 1]
                        if (CjkLyricsHighlightPolicy.shouldSoftBreak(
                                prevBeginMs = slotBeginMs[curIdx],
                                prevEndMs = slotEndMs[curIdx],
                                nextBeginMs = slotBeginMs[nxtIdx],
                                nextEndMs = slotEndMs[nxtIdx],
                            )
                        ) {
                            val bPos = slotEndOffsets[ri] - 1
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
                val tokenSlices = ArrayList<List<Int>>()
                var rCursor = 0
                for (range in rawRanges) {
                    val startRi = rCursor
                    while (rCursor < runSlotCount && slotEndOffsets[rCursor] <= range.last + 1) {
                        rCursor++
                    }
                    if (rCursor == startRi && rCursor < runSlotCount && range.last + 1 < slotEndOffsets[rCursor]) {
                        continue
                    }
                    if (rCursor > startRi) {
                        val sliceIndices = (startRi until rCursor).map { group[pos + it] }
                        val charCount = sliceIndices.sumOf { slotCoreText[it].length }
                        if (charCount <= maxSegLen) {
                            tokenSlices += sliceIndices
                        } else if (language == CjkLyricsHighlightPolicy.LANGUAGE_CHINESE) {
                            for (single in sliceIndices) tokenSlices += listOf(single)
                        } else {
                            var cur = 0
                            while (cur < sliceIndices.size) {
                                var end = cur
                                var accChars = 0
                                while (end < sliceIndices.size && (end == cur || accChars + slotCoreText[sliceIndices[end]].length <= maxSegLen)) {
                                    accChars += slotCoreText[sliceIndices[end]].length
                                    end++
                                }
                                tokenSlices += sliceIndices.subList(cur, end)
                                cur = end
                            }
                        }
                    }
                }
                while (rCursor < runSlotCount) {
                    tokenSlices += listOf(group[pos + rCursor])
                    rCursor++
                }

                for (slice in tokenSlices) {
                    val wordBegin = slotBeginMs[slice.first()]
                    val wordEnd = slotEndMs[slice.last()]
                    val wordDur = wordEnd - wordBegin
                    val charCount = slice.sumOf { slotCoreText[it].length }
                    var maxCharDur = 0f
                    var minLeft = Float.POSITIVE_INFINITY
                    var maxRight = Float.NEGATIVE_INFINITY
                    for (si in slice) {
                        if (slotMaxCharDurMs[si] > maxCharDur) maxCharDur = slotMaxCharDurMs[si]
                        val s = slots[si]
                        if (s.restLeft < minLeft) minLeft = s.restLeft
                        if (s.restRight > maxRight) maxRight = s.restRight
                    }
                    val emphasized = CjkLyricsHighlightPolicy.isCjkWordEmphasized(
                        isBackground = false,
                        isL0 = false,
                        language = language,
                        charCount = charCount,
                        wordDurationMs = wordDur,
                        maxCharDurationMs = maxCharDur,
                    )
                    val peak = if (emphasized) CjkLyricsHighlightPolicy.cjkWordPeakScale(wordDur) else 1f
                    val (fadeStart, fadeEnd) = if (emphasized) {
                        resolveWordFadeWindow(
                            wordBeginMs = wordBegin,
                            wordEndMs = wordEnd,
                            leaveMs = leaveMs,
                            lineSwitchStartMs = lineSwitchStartMs,
                            leaveLeadMs = leaveLeadMs,
                        )
                    } else {
                        wordEnd to wordEnd
                    }
                    if (emphasized) {
                        anyEmphasized = true
                        if (wordBegin < firstBegin) firstBegin = wordBegin
                        if (fadeEnd > lastEnd) lastEnd = fadeEnd
                    }
                    spans += VisualSpan(
                        slotIndices = slice.toIntArray(),
                        slotBeginMs = FloatArray(slice.size) { i -> slotBeginMs[slice[i]] },
                        slotEndMs = FloatArray(slice.size) { i -> slotEndMs[slice[i]] },
                        restLeft = minLeft,
                        restRight = maxRight,
                        emphasizedCjk = emphasized,
                        peakScale = peak,
                        wordBeginMs = wordBegin,
                        wordEndMs = wordEnd,
                        fadeStartMs = fadeStart,
                        fadeEndMs = fadeEnd,
                    )
                }
                pos = runEnd + 1
            }
            val lineHasEmphasized = spans.any { it.emphasizedCjk }
            visualLines += VisualLinePlan(
                spans = spans,
                isRtl = isRtl,
                hasEmphasizedCjk = lineHasEmphasized,
            )
        }

        if (!anyEmphasized) return null
        return LineHighlightPlan(
            language = language,
            slots = slots,
            visualLines = visualLines,
            availableLeft = availableLeft,
            availableRight = availableRight,
            isRtl = isRtl,
            firstBeginMs = firstBegin,
            lastEndMs = lastEnd,
            hasEmphasizedCjk = true,
        )
    }

    internal val EMPTY_LINE_EVALUATION = LineFrameEvaluation(
        anyActiveTransformOrGlow = false,
        slots = emptyArray(),
    )

    /**
     * 在指定播放时间 [positionMs] 评估整行各前景词槽位的缩放、水平弹性避让位移与柔光强度。
     */
    fun evaluateLineFrame(
        plan: LineHighlightPlan,
        positionMs: Double,
    ): LineFrameEvaluation {
        if (!plan.hasEmphasizedCjk || positionMs < plan.firstBeginMs || positionMs > plan.lastEndMs) {
            return EMPTY_LINE_EVALUATION
        }
        val out = arrayOfNulls<SlotFrameState>(plan.slots.size)
        var anyActive = false
        val alignment = if (plan.isRtl) 1 else -1

        for (line in plan.visualLines) {
            if (!line.hasEmphasizedCjk) continue
            val spans = line.spans
            val n = spans.size
            if (n == 0) continue

            val spanLefts = FloatArray(n)
            val spanRights = FloatArray(n)
            val leftExp = FloatArray(n)
            val rightExp = FloatArray(n)
            val spanShifts = FloatArray(n)
            val scaleDampings = FloatArray(n)
            val spanEmphases = arrayOfNulls<FloatArray>(n)

            for (i in 0 until n) {
                val span = spans[i]
                spanLefts[i] = span.restLeft
                spanRights[i] = span.restRight
                if (!span.emphasizedCjk) continue
                val count = span.slotIndices.size
                val emps = FloatArray(count)
                var scaledW = 0f
                for (c in 0 until count) {
                    val riseStart = span.slotBeginMs[c]
                    val fallStart: Float
                    val phaseDur: Float
                    if (span.fadeEndMs <= riseStart) {
                        fallStart = riseStart
                        phaseDur = 0f
                    } else if (riseStart < span.fadeStartMs) {
                        fallStart = span.fadeStartMs
                        phaseDur = (span.fadeEndMs - fallStart)
                            .coerceIn(1f, CjkLyricsHighlightPolicy.HIGHLIGHT_TRAIL_FADE_MS)
                    } else {
                        fallStart = (riseStart + span.fadeEndMs) * 0.5f
                        phaseDur = (span.fadeEndMs - fallStart)
                            .coerceIn(1f, CjkLyricsHighlightPolicy.HIGHLIGHT_TRAIL_FADE_MS)
                    }
                    val emp = evaluateWordEmphasis(
                        riseStartMs = riseStart,
                        fallStartMs = fallStart,
                        phaseDurationMs = phaseDur,
                        positionMs = positionMs,
                    )
                    emps[c] = emp
                    val slotW = plan.slots[span.slotIndices[c]].width
                    scaledW += slotW * (1f + (span.peakScale - 1f) * emp)
                }
                spanEmphases[i] = emps
                val expansion = ((scaledW - span.width) * 0.5f).coerceAtLeast(0f)
                leftExp[i] = expansion
                rightExp[i] = expansion
            }

            CjkLyricsHighlightPolicy.computeSpanHorizontalShifts(
                spanLefts = spanLefts,
                spanRights = spanRights,
                leftExpansions = leftExp,
                rightExpansions = rightExp,
                availableLeft = plan.availableLeft,
                availableRight = plan.availableRight,
                alignment = alignment,
                outShifts = spanShifts,
                outScaleFactors = scaleDampings,
            )

            for (i in 0 until n) {
                val span = spans[i]
                val shift = spanShifts[i]
                if (!span.emphasizedCjk) {
                    if (abs(shift) > 0.01f) {
                        anyActive = true
                        for (slotIdx in span.slotIndices) {
                            out[slotIdx] = SlotFrameState(
                                slotIndex = slotIdx,
                                emphasizedCjk = false,
                                scale = 1f,
                                translationX = shift,
                                glowFactor = 0f,
                                glowAlpha = 0,
                                runBeginMs = 0f,
                                runEndMs = 0f,
                                runFadeStartMs = 0f,
                                runFadeEndMs = 0f,
                                runDstLeft = 0f,
                                runDstRight = 0f,
                                isFirstInRun = false,
                                isLastInRun = false,
                                isRtl = line.isRtl,
                            )
                        }
                    }
                    continue
                }

                val emps = spanEmphases[i] ?: continue
                val damp = scaleDampings[i]
                val count = span.slotIndices.size
                val scales = FloatArray(count)
                var totalScaledW = 0f
                for (c in 0 until count) {
                    val sc = 1f + (span.peakScale - 1f) * emps[c] * damp
                    scales[c] = sc
                    totalScaledW += plan.slots[span.slotIndices[c]].width * sc
                }

                val runDstLeft = span.centerX - totalScaledW * 0.5f + shift
                val runDstRight = span.centerX + totalScaledW * 0.5f + shift
                val runW = (runDstRight - runDstLeft).coerceAtLeast(0.5f)

                var cursor = span.centerX - totalScaledW * 0.5f
                for (c in 0 until count) {
                    val slotIdx = span.slotIndices[c]
                    val slot = plan.slots[slotIdx]
                    val sc = scales[c]
                    val scaledW = slot.width * sc
                    val targetCenter = cursor + scaledW * 0.5f
                    val tx = (targetCenter - slot.centerX) + shift
                    cursor += scaledW

                    val normCenterX = (((targetCenter + shift) - runDstLeft) / runW).coerceIn(0f, 1f)
                    val g0 = CjkLyricsHighlightPolicy.highlightSpatialFactor(
                        span.wordBeginMs, span.wordEndMs, 0f, positionMs, line.isRtl, span.fadeStartMs, span.fadeEndMs,
                    )
                    val gMid = CjkLyricsHighlightPolicy.highlightSpatialFactor(
                        span.wordBeginMs, span.wordEndMs, normCenterX, positionMs, line.isRtl, span.fadeStartMs, span.fadeEndMs,
                    )
                    val g1 = CjkLyricsHighlightPolicy.highlightSpatialFactor(
                        span.wordBeginMs, span.wordEndMs, 1f, positionMs, line.isRtl, span.fadeStartMs, span.fadeEndMs,
                    )
                    val glowMax = maxOf(g0, gMid, g1)
                    val glowAlpha = CjkLyricsHighlightPolicy.emphasisGlowAlpha(gMid)
                    if (glowMax > 0.004f || abs(sc - 1f) > 0.001f || abs(tx) > 0.01f) {
                        anyActive = true
                        out[slotIdx] = SlotFrameState(
                            slotIndex = slotIdx,
                            emphasizedCjk = true,
                            scale = sc,
                            translationX = tx,
                            glowFactor = gMid,
                            glowAlpha = glowAlpha,
                            runBeginMs = span.wordBeginMs,
                            runEndMs = span.wordEndMs,
                            runFadeStartMs = span.fadeStartMs,
                            runFadeEndMs = span.fadeEndMs,
                            runDstLeft = runDstLeft,
                            runDstRight = runDstRight,
                            isFirstInRun = c == 0,
                            isLastInRun = c == count - 1,
                            isRtl = line.isRtl,
                        )
                    }
                }
            }
        }
        return LineFrameEvaluation(anyActiveTransformOrGlow = anyActive, slots = out)
    }

    /**
     * 采样 Apple Music `FullWidthAlphaGradientFlexboxLayout` 单条水平渐变遮罩在指定 X 坐标处的归一化亮度 `[0, 1]`。
     */
    fun sampleMaskBrightnessAtX(
        xInFlexbox: Float,
        flexboxWidth: Float,
        colors: IntArray?,
        positions: FloatArray?,
    ): Float {
        if (colors == null || colors.isEmpty() || flexboxWidth <= 0.5f) return 0f
        val normX = (xInFlexbox / flexboxWidth).coerceIn(0f, 1f)
        val alpha = interpolateMaskAlpha(normX, colors, positions)
        return ((alpha - APPLE_FG_UNSUNG_ALPHA) / (APPLE_FG_SUNG_ALPHA - APPLE_FG_UNSUNG_ALPHA))
            .coerceIn(0f, 1f)
    }

    internal fun interpolateMaskAlpha(
        normX: Float,
        colors: IntArray,
        positions: FloatArray?,
    ): Float {
        val count = colors.size
        if (count == 1) return ((colors[0] ushr 24) and 0xFF).toFloat()
        val hasPositions = positions != null && positions.size == count
        fun posAt(index: Int): Float = if (hasPositions) {
            positions!![index]
        } else {
            index.toFloat() / (count - 1).toFloat()
        }
        if (normX <= posAt(0)) return ((colors[0] ushr 24) and 0xFF).toFloat()
        val last = count - 1
        if (normX >= posAt(last)) return ((colors[last] ushr 24) and 0xFF).toFloat()
        for (i in 0 until last) {
            val p0 = posAt(i)
            val p1 = posAt(i + 1)
            if (normX <= p1) {
                val a0 = ((colors[i] ushr 24) and 0xFF).toFloat()
                val a1 = ((colors[i + 1] ushr 24) and 0xFF).toFloat()
                val span = p1 - p0
                if (span <= 1e-5f) return a1
                val t = ((normX - p0) / span).coerceIn(0f, 1f)
                return a0 + (a1 - a0) * t
            }
        }
        return ((colors[last] ushr 24) and 0xFF).toFloat()
    }

    /**
     * 解析单个强化 CJK 词的退光与缩回窗口 `[fadeStartMs, fadeEndMs]`：
     * - 未提供 `leaveMs` 或行间空档充裕（`leaveMs - leaveLeadMs >= wordEndMs + 600ms`）：
     *   保持 `wordEndMs .. wordEndMs + 600ms`（句中词、长间隙与进间奏行不受影响）。
     * - 紧邻/中等间隙连句（`wordBeginMs < targetEnd < wordEndMs + 600ms`）：
     *   终点对齐至 `leaveMs - leaveLeadMs`（与 Apple Music 切句上移动画完成同帧归位）；
     *   当提供 `lineSwitchStartMs`（原生整行缩放启动时刻 `t_switch + 50ms`）时，起点与切句动作同步起步，
     *   且保底不早于 `wordBeginMs + minRise`、不晚于 `wordEndMs`，配合 C2 `smootherStep` 全程随切句平滑缩回。
     */
    internal fun resolveWordFadeWindow(
        wordBeginMs: Float,
        wordEndMs: Float,
        leaveMs: Float?,
        lineSwitchStartMs: Float? = null,
        leaveLeadMs: Float = CjkLyricsHighlightPolicy.TRAIL_LEAVE_MARGIN_MS,
    ): Pair<Float, Float> {
        val defaultEnd = wordEndMs + CjkLyricsHighlightPolicy.HIGHLIGHT_TRAIL_FADE_MS
        if (leaveMs == null || !leaveMs.isFinite()) {
            return wordEndMs to defaultEnd
        }
        val safeLead = leaveLeadMs.coerceAtLeast(CjkLyricsHighlightPolicy.TRAIL_LEAVE_MARGIN_MS)
        val targetEnd = leaveMs - safeLead
        if (targetEnd <= wordBeginMs) {
            return wordBeginMs to wordBeginMs
        }
        if (targetEnd >= defaultEnd) {
            return wordEndMs to defaultEnd
        }
        val avail = (targetEnd - wordBeginMs).coerceAtLeast(0f)
        val nominalRise = minOf(
            CjkLyricsHighlightPolicy.HIGHLIGHT_RISE_MS,
            (wordEndMs - wordBeginMs).coerceAtLeast(1f) * 0.25f,
        ).coerceAtLeast(1f)
        val minRise = minOf(nominalRise, avail * 0.30f)
        val defaultStart = maxOf(
            minOf(wordEndMs, leaveMs - CjkLyricsHighlightPolicy.DEFAULT_FILL_SETTLE_MS) +
                CjkLyricsHighlightPolicy.TRAIL_ACTIVE_LEAD_OFFSET_MS,
            targetEnd - CjkLyricsHighlightPolicy.HIGHLIGHT_TRAIL_FADE_MS,
        )
        val syncedStart = if (lineSwitchStartMs != null && lineSwitchStartMs.isFinite()) {
            minOf(defaultStart, lineSwitchStartMs)
        } else {
            defaultStart
        }
        val fadeStart = minOf(
            wordEndMs,
            maxOf(
                syncedStart,
                targetEnd - CjkLyricsHighlightPolicy.HIGHLIGHT_TRAIL_FADE_MS,
                wordBeginMs + minRise,
            ),
        ).coerceAtMost(targetEnd)
        return fadeStart to targetEnd
    }

    /**
     * 评估单个强化字槽位的缩放强度 `[0, 1]`：
     * - 抬升段沿用 `CjkLyricsHighlightPolicy.ease` 保持灵敏起势；
     * - 回落段采用 C2 连续 `1 - smootherStep`（起点斜率为 0），与空间退光曲线严格同步，
     *   避免 `1 - ease` 在回落首 30% 骤降 52% 造成的“切句前突然缩回”观感。
     */
    internal fun evaluateWordEmphasis(
        riseStartMs: Float,
        fallStartMs: Float,
        phaseDurationMs: Float,
        positionMs: Double,
    ): Float {
        if (phaseDurationMs <= 0f || positionMs <= riseStartMs) return 0f
        val p = positionMs.toFloat()
        if (p < fallStartMs) {
            val riseFrac = ((p - riseStartMs) / phaseDurationMs).coerceIn(0f, 1f)
            return CjkLyricsHighlightPolicy.ease(riseFrac)
        }
        val cancelRiseFrac = ((fallStartMs - riseStartMs) / phaseDurationMs).coerceIn(0f, 1f)
        val actualAtCancel = CjkLyricsHighlightPolicy.ease(cancelRiseFrac)
        val fallFrac = ((p - fallStartMs) / phaseDurationMs).coerceIn(0f, 1f)
        if (fallFrac >= 1f) return 0f
        return actualAtCancel * (1f - CjkLyricsHighlightPolicy.smootherStep(fallFrac))
    }

    /** 计算 `AlphaGradientFrameLayout` 上下边缘渐隐的透明度衰减系数 `[0, 1]`。 */
    fun computeVerticalEdgeFade(
        centerYInContainer: Float,
        containerHeight: Float,
        topFadePx: Int,
        bottomFadePx: Int,
    ): Float {
        if (containerHeight <= 0f) return 0f
        val topFade = if (topFadePx > 0) {
            (centerYInContainer / topFadePx.toFloat()).coerceIn(0f, 1f)
        } else {
            1f
        }
        val bottomFade = if (bottomFadePx > 0) {
            ((containerHeight - centerYInContainer) / bottomFadePx.toFloat()).coerceIn(0f, 1f)
        } else {
            1f
        }
        return minOf(topFade, bottomFade)
    }
}
