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

class AppleLyricsCjkHighlightEngineTest {

    @Test
    fun `buildLinePlan returns null for pure latin lyrics`() {
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("Hello", 0f, 1500f),
            AppleLyricsCjkHighlightEngine.TimedWord(" ", 1500f, 1500f, isWhitespace = true),
            AppleLyricsCjkHighlightEngine.TimedWord("world", 1500f, 3000f),
        )
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "Hello", 0f, 120f, 0f, 60f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "world", 140f, 260f, 0f, 60f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 600f,
        )
        assertNull(plan)
    }

    @Test
    fun `buildLinePlan and evaluateLineFrame emphasize long Chinese word and push neighbors without overlap`() {
        // “我 执着 你” -> 中间“执着”为 1800ms 词组（peakScale ≈ 1.112），左右各一个普通字
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("我", 0f, 300f),
            AppleLyricsCjkHighlightEngine.TimedWord("执", 300f, 1200f),
            AppleLyricsCjkHighlightEngine.TimedWord("着", 1200f, 2100f),
            AppleLyricsCjkHighlightEngine.TimedWord("你", 2100f, 2400f),
        )
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "我", 0f, 80f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "执", 80f, 160f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(2, "着", 160f, 240f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(3, "你", 240f, 320f, 0f, 70f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 500f,
            leaveMs = 2600f,
            segmenter = { text, _, _ ->
                assertEquals("我执着你", text)
                listOf(0..0, 1..2, 3..3)
            },
        )
        assertNotNull(plan)
        val nonNullPlan = plan!!
        assertEquals(CjkLyricsHighlightPolicy.LANGUAGE_CHINESE, nonNullPlan.language)

        // 唱到“执”中段：“执”已经抬升并发光，“着”尚未到 beginMs 不偷跑缩放
        val atZhi = AppleLyricsCjkHighlightEngine.evaluateLineFrame(nonNullPlan, 900.0)
        assertTrue(atZhi.anyActiveTransformOrGlow)
        val zhiState = atZhi.slots[1]
        val zhuoState = atZhi.slots[2]
        assertNotNull(zhiState)
        assertTrue("执 should scale up: ${zhiState!!.scale}", zhiState.scale > 1.05f)
        assertTrue("执 should glow: ${zhiState.glowAlpha}", zhiState.glowAlpha > 0)
        assertNotNull(zhuoState)
        assertEquals("着 should not pre-scale before its beginMs", 1.0f, zhuoState!!.scale, 0.001f)

        // 唱到“着”后段：两字均抬升，且相邻槽位不压字
        val atBoth = AppleLyricsCjkHighlightEngine.evaluateLineFrame(nonNullPlan, 1800.0)
        val s0 = atBoth.slots[0]
        val s1 = atBoth.slots[1]!!
        val s2 = atBoth.slots[2]!!
        val s3 = atBoth.slots[3]
        assertTrue("Both 执 & 着 scaled", s1.scale > 1.05f && s2.scale > 1.05f)
        val right0 = slots[0].restRight + (s0?.translationX ?: 0f)
        val left1 = slots[1].centerX + s1.translationX - slots[1].width * s1.scale * 0.5f
        val right1 = slots[1].centerX + s1.translationX + slots[1].width * s1.scale * 0.5f
        val left2 = slots[2].centerX + s2.translationX - slots[2].width * s2.scale * 0.5f
        val right2 = slots[2].centerX + s2.translationX + slots[2].width * s2.scale * 0.5f
        val left3 = slots[3].restLeft + (s3?.translationX ?: 0f)
        assertTrue("0 and 1 non-overlapping: $right0 <= $left1", right0 <= left1 + 0.1f)
        assertTrue("1 and 2 non-overlapping: $right1 <= $left2", right1 <= left2 + 0.1f)
        assertTrue("2 and 3 non-overlapping: $right2 <= $left3", right2 <= left3 + 0.1f)

        // 切行 leaveMs 之后应彻底归零
        val afterLeave = AppleLyricsCjkHighlightEngine.evaluateLineFrame(nonNullPlan, 2650.0)
        assertFalse(afterLeave.anyActiveTransformOrGlow)
    }

    @Test
    fun `sampleMaskBrightnessAtX accurately interpolates Apple Music 30dp alpha gradient`() {
        val sung = (0xF0 shl 24) or 0x00FFFFFF
        val unsung = (0x2E shl 24) or 0x00FFFFFF
        val colors = intArrayOf(sung, sung, unsung, unsung)
        val positions = floatArrayOf(0f, 0.4f, 0.6f, 1f)

        assertEquals(1f, AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(100f, 1000f, colors, positions), 0.001f)
        assertEquals(0.5f, AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(500f, 1000f, colors, positions), 0.01f)
        assertEquals(0f, AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(800f, 1000f, colors, positions), 0.001f)
    }

    @Test
    fun `computeVerticalEdgeFade attenuates near top and bottom fades`() {
        assertEquals(1f, AppleLyricsCjkHighlightEngine.computeVerticalEdgeFade(500f, 1000f, 100, 100), 0.001f)
        assertEquals(0.5f, AppleLyricsCjkHighlightEngine.computeVerticalEdgeFade(50f, 1000f, 100, 100), 0.001f)
        assertEquals(0.25f, AppleLyricsCjkHighlightEngine.computeVerticalEdgeFade(975f, 1000f, 100, 100), 0.001f)
        assertEquals(0f, AppleLyricsCjkHighlightEngine.computeVerticalEdgeFade(-10f, 1000f, 100, 100), 0.001f)
    }

    @Test
    fun `buildLinePlan preserves TTML punctuation tokens with isWhitespace=true and trailing-punct merged slots`() {
        // 还原 Apple Music 真实 TTML + kka.u0 视图结构：
        // TTML 中 “，” 带 isWhitespace=true 且 endMs==beginMs；kka.u0 将 “，” 并入前一个槽位 “着，”。
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("执", 200f, 1000f, isWhitespace = false),
            AppleLyricsCjkHighlightEngine.TimedWord("着", 1000f, 2000f, isWhitespace = false),
            AppleLyricsCjkHighlightEngine.TimedWord("，", 2000f, 2000f, isWhitespace = true),
            AppleLyricsCjkHighlightEngine.TimedWord("你", 2100f, 2500f, isWhitespace = false),
        )
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "执", 0f, 80f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "着，", 80f, 190f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(2, "你", 190f, 270f, 0f, 70f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 500f,
            leaveMs = 2800f,
            segmenter = { text, _, _ ->
                // “着，” 的尾随标点应在 “着” 后断开词段，不会把 “你” 拼进同一词
                when (text) {
                    "执着" -> listOf(0..1)
                    "你" -> listOf(0..0)
                    else -> listOf(0 until text.length)
                }
            },
        )
        assertNotNull("Line with TTML punctuation should still produce a highlight plan", plan)
        val eval = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan!!, 1500.0)
        assertTrue(eval.anyActiveTransformOrGlow)
        val zhi = eval.slots[0]
        val zhuoPunct = eval.slots[1]
        assertNotNull(zhi)
        assertNotNull(zhuoPunct)
        assertTrue("执 should be emphasized", zhi!!.emphasizedCjk && zhi.scale > 1.05f)
        assertTrue("着， should stay emphasized despite trailing punctuation", zhuoPunct!!.emphasizedCjk && zhuoPunct.scale > 1.04f)
        assertTrue("着， should have glow alpha", zhuoPunct.glowAlpha > 0)
    }

    @Test
    fun `buildLinePlan falls back to core-char alignment when punctuation differs between TTML and views`() {
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("<b>记</b>", 100f, 900f),
            AppleLyricsCjkHighlightEngine.TimedWord("忆", 900f, 1900f),
            AppleLyricsCjkHighlightEngine.TimedWord("…", 1900f, 1900f, isWhitespace = true),
        )
        // 视图侧无省略号（或标点被省略），去标点核心字符数仍 1:1 匹配
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "记", 0f, 80f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "忆", 80f, 160f, 0f, 70f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 400f,
            segmenter = { _, _, _ -> listOf(0..1) },
        )
        assertNotNull("Core-char fallback should align HTML/punctuation mismatch", plan)
        val eval = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan!!, 1300.0)
        assertTrue(eval.anyActiveTransformOrGlow)
        assertTrue(eval.slots[0]!!.emphasizedCjk)
        assertTrue(eval.slots[1]!!.emphasizedCjk)
    }

    @Test
    fun `evaluateLineFrame returns shared empty evaluation outside time window or without emphasis`() {
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("执", 500f, 1300f),
            AppleLyricsCjkHighlightEngine.TimedWord("着", 1300f, 2200f),
        )
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "执", 0f, 80f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "着", 80f, 160f, 0f, 70f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 400f,
            leaveMs = 2500f,
            segmenter = { _, _, _ -> listOf(0..1) },
        )!!

        val beforeStart = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 499.0)
        assertSame(AppleLyricsCjkHighlightEngine.EMPTY_LINE_EVALUATION, beforeStart)
        assertFalse(beforeStart.anyActiveTransformOrGlow)
        assertEquals(0, beforeStart.slots.size)

        val afterEnd = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, plan.lastEndMs + 1.0)
        assertSame(AppleLyricsCjkHighlightEngine.EMPTY_LINE_EVALUATION, afterEnd)
        assertFalse(afterEnd.anyActiveTransformOrGlow)
        assertEquals(0, afterEnd.slots.size)

        val nonEmphasizedPlan = plan.copy(hasEmphasizedCjk = false)
        val noEmphasis = AppleLyricsCjkHighlightEngine.evaluateLineFrame(nonEmphasizedPlan, 1000.0)
        assertSame(AppleLyricsCjkHighlightEngine.EMPTY_LINE_EVALUATION, noEmphasis)
        assertFalse(noEmphasis.anyActiveTransformOrGlow)
        assertEquals(0, noEmphasis.slots.size)
    }

    @Test
    fun `evaluateWordEmphasis falls with C2 smootherStep avoiding abrupt pre-switch collapse`() {
        val atFallStart = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 0f,
            fallStartMs = 1_000f,
            phaseDurationMs = 400f,
            positionMs = 1_000.0,
        )
        assertEquals(1f, atFallStart, 0.0001f)
        val atQuarter = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 0f,
            fallStartMs = 1_000f,
            phaseDurationMs = 400f,
            positionMs = 1_100.0,
        )
        val atHalf = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 0f,
            fallStartMs = 1_000f,
            phaseDurationMs = 400f,
            positionMs = 1_200.0,
        )
        val atThreeQuarter = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 0f,
            fallStartMs = 1_000f,
            phaseDurationMs = 400f,
            positionMs = 1_300.0,
        )
        val atEnd = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 0f,
            fallStartMs = 1_000f,
            phaseDurationMs = 400f,
            positionMs = 1_400.0,
        )
        assertTrue("Quarter fall should stay gentle (>0.85), got $atQuarter", atQuarter > 0.85f && atQuarter < 0.95f)
        assertEquals(0.5f, atHalf, 0.001f)
        assertTrue("Three-quarter fall should mirror quarter (<0.15), got $atThreeQuarter", atThreeQuarter > 0.05f && atThreeQuarter < 0.15f)
        assertEquals(0f, atEnd, 0.0001f)
    }

    @Test
    fun `resolveWordFadeWindow aligns tight end-of-line shrink with Apple Music line switch while leaving mid-line and interlude untouched`() {
        // 1) 紧邻连句（gap=0ms, offset=480ms, t_switch+50=9570ms, nextLineBegin=10000ms）：
        //    缩回与退光在 [9570, 9952]（382ms）内随切句同步完成，不再拖到 10000ms 之后
        val (tightStart, tightEnd) = AppleLyricsCjkHighlightEngine.resolveWordFadeWindow(
            wordBeginMs = 8_500f,
            wordEndMs = 10_000f,
            leaveMs = 10_000f,
            lineSwitchStartMs = 9_570f,
            leaveLeadMs = 48f,
        )
        assertEquals(9_570f, tightStart, 0.01f)
        assertEquals(9_952f, tightEnd, 0.01f)

        // 2) 中等间隙连句（gap=400ms, offset≈578ms, t_switch+50≈9872ms, nextLineBegin=10400ms）：
        //    从 9872ms 平滑起步并在 10352ms 随上移结束同步归零
        val (midGapStart, midGapEnd) = AppleLyricsCjkHighlightEngine.resolveWordFadeWindow(
            wordBeginMs = 8_500f,
            wordEndMs = 10_000f,
            leaveMs = 10_400f,
            lineSwitchStartMs = 9_872f,
            leaveLeadMs = 48f,
        )
        assertEquals(9_872f, midGapStart, 0.01f)
        assertEquals(10_352f, midGapEnd, 0.01f)

        // 3) 同行句中词（wordEnd=3500ms, defaultEnd=4100ms << 9952ms）：保持自然 600ms，不受切句影响
        val (midLineStart, midLineEnd) = AppleLyricsCjkHighlightEngine.resolveWordFadeWindow(
            wordBeginMs = 2_000f,
            wordEndMs = 3_500f,
            leaveMs = 10_000f,
            lineSwitchStartMs = 9_570f,
            leaveLeadMs = 48f,
        )
        assertEquals(3_500f, midLineStart, 0.01f)
        assertEquals(4_100f, midLineEnd, 0.01f)

        // 4) 进间奏/长间隙与重叠句（leaveMs=null）：保持完整 wordEnd..wordEnd+600ms
        val (interludeStart, interludeEnd) = AppleLyricsCjkHighlightEngine.resolveWordFadeWindow(
            wordBeginMs = 8_500f,
            wordEndMs = 10_000f,
            leaveMs = 18_000f,
            lineSwitchStartMs = 17_300f,
            leaveLeadMs = 48f,
        )
        assertEquals(10_000f, interludeStart, 0.01f)
        assertEquals(10_600f, interludeEnd, 0.01f)

        val (overlapStart, overlapEnd) = AppleLyricsCjkHighlightEngine.resolveWordFadeWindow(
            wordBeginMs = 13_500f,
            wordEndMs = 15_000f,
            leaveMs = null,
            lineSwitchStartMs = null,
            leaveLeadMs = 48f,
        )
        assertEquals(15_000f, overlapStart, 0.01f)
        assertEquals(15_600f, overlapEnd, 0.01f)
    }

    @Test
    fun `buildLinePlan completes tight end-of-line multi-char emphasis shrink before nextLineBegin while letting late tail char rise smoothly`() {
        // 3 字句末词 “舍不得” (8500..9000, 9000..9600, 9600..10000)，下一句紧接 10000ms
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("舍", 8_500f, 9_000f),
            AppleLyricsCjkHighlightEngine.TimedWord("不", 9_000f, 9_600f),
            AppleLyricsCjkHighlightEngine.TimedWord("得", 9_600f, 10_000f),
        )
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "舍", 0f, 80f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "不", 80f, 160f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(2, "得", 160f, 240f, 0f, 70f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 500f,
            leaveMs = 10_000f,
            lineSwitchStartMs = 9_570f,
            leaveLeadMs = 48f,
            segmenter = { _, _, _ -> listOf(0..2) },
        )!!

        // 切句中段（9776ms）：前两字正在平滑缩回，尾字“得”已顺滑起势放大
        val midSwitch = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 9_776.0)
        assertTrue(midSwitch.anyActiveTransformOrGlow)
        assertTrue("尾字“得”应在切句中段完成顺滑起势: ${midSwitch.slots[2]?.scale}", (midSwitch.slots[2]?.scale ?: 1f) > 1.05f)
        assertTrue("首字“舍”应在切句中段已缩回约一半: ${midSwitch.slots[0]?.scale}", (midSwitch.slots[0]?.scale ?: 1f) in 1.02f..1.07f)

        // 切句完成瞬间（10000ms）：整词已随切句同步缩回默认，零切句后滞后缩回
        val atSwitchEnd = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 10_000.0)
        assertFalse(atSwitchEnd.anyActiveTransformOrGlow)
    }
}
