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
    fun `evaluateVerticalEdgeFadeAtY matches Apple Music AlphaGradientFrameLayout multi-stop playback controls mask`() {
        // 复现 PlayerLyricsViewFragment.X1() 播控栏显示态渐变：
        // containerHeight=2200, topFade=154 (7%), bottomControls=800 (f4=0.3636),
        // bottomFade = 800 + 0.2775*2200 = 1410, f5 = 0.3636 + 0.2775 = 0.6411,
        // bottomPositions = [0, 0.24/f5, 0.2775/f5, 1.0], bottomColors = [255, 13, 0, 0]。
        val h = 2200f
        val topFade = 154
        val controlsH = 800f
        val f4 = controlsH / h
        val f5 = f4 + 0.2775f
        val bottomFade = (controlsH + h * 0.2775f).toInt()
        val controlsVisibleSpec = AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec(
            containerHeight = h,
            paddingTop = 0f,
            paddingBottom = 0f,
            topFadePx = topFade,
            bottomFadePx = bottomFade,
            topColors = intArrayOf(0x00000000, 0xFF000000.toInt()),
            topPositions = floatArrayOf(0f, 1f),
            bottomColors = intArrayOf(0xFF000000.toInt(), (13 shl 24), 0x00000000, 0x00000000),
            bottomPositions = floatArrayOf(0f, 0.24f / f5, 0.2775f / f5, 1f),
        )

        // 中部可视区完全不衰减
        assertEquals(1f, AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(500f, controlsVisibleSpec), 0.001f)
        // 顶部 50% 渐隐带
        assertEquals(0.5f, AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(77f, controlsVisibleSpec), 0.01f)
        // 播控栏上沿（y = h - controlsH = 1400）：到达 0.2775/f5，彻底为 0
        assertEquals(0f, AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(1400f, controlsVisibleSpec), 0.005f)
        // 播控栏进度条/播放按钮区域（y = 1650、1900）：旧线性算法误算 0.39 / 0.21 导致浮层，新算法严格为 0
        assertEquals(0f, AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(1650f, controlsVisibleSpec), 0.001f)
        assertEquals(0f, AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(1900f, controlsVisibleSpec), 0.001f)

        // 播控栏隐藏态（p0=[255, 153, 77, 0] @ [0, 0.3, 0.6, 1.0]）：y=1400 仍应保持较高可见度
        val controlsHiddenSpec = AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec(
            containerHeight = h,
            topFadePx = topFade,
            bottomFadePx = bottomFade,
            topColors = intArrayOf(0x00000000, 0xFF000000.toInt()),
            topPositions = floatArrayOf(0f, 1f),
            bottomColors = intArrayOf(0xFF000000.toInt(), (153 shl 24), (77 shl 24), 0x00000000),
            bottomPositions = floatArrayOf(0f, 0.3f, 0.6f, 1f),
        )
        val hiddenAt1400 = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(1400f, controlsHiddenSpec)
        assertTrue("Controls hidden at y=1400 should remain visible (>0.4), got $hiddenAt1400", hiddenAt1400 > 0.4f)
        assertEquals(0f, AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(h, controlsHiddenSpec), 0.001f)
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

        // 切句中段（9776ms）：前两字沿 Apple xq4.j 曲线已大幅收拢（不再滞留在半峰），尾字“得”完成顺滑起势
        val midSwitch = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 9_776.0)
        assertTrue(midSwitch.anyActiveTransformOrGlow)
        assertTrue("尾字“得”应在切句中段完成顺滑起势: ${midSwitch.slots[2]?.scale}", (midSwitch.slots[2]?.scale ?: 1f) > 1.05f)
        assertTrue(
            "首字“舍”应在切句中段随 kka.g0(xq4.j) 平滑收拢至接近静止: ${midSwitch.slots[0]?.scale}",
            (midSwitch.slots[0]?.scale ?: 1f) in 1.003f..1.03f,
        )

        // 切句完成瞬间（10000ms）：整词已随切句同步缩回默认，零切句后滞后缩回
        val atSwitchEnd = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 10_000.0)
        assertFalse(atSwitchEnd.anyActiveTransformOrGlow)
    }

    @Test
    fun `resolveWordFadeWindowSpec aligns end-of-line fade to immediate 360ms switch window and smooth ease curve`() {
        // 1) 中等间隙连句（《喜欢你》Line 29->30 gap=407ms, offset≈582ms, t_switch≈195149ms, window=[195149..195509]）：
        //    取消 50ms 死等，从 t_switch 立即温和起收并在 360ms 内完成，且启用 syncedToLineSwitch
        val l29End = 195_324f
        val l30Begin = 195_731f
        val swStart = AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(l29End, l30Begin)!!
        val swEnd = AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeEndMs(l29End, l30Begin)!!
        assertEquals(360f, swEnd - swStart, 0.5f)
        val spec29 = AppleLyricsCjkHighlightEngine.resolveWordFadeWindowSpec(
            wordBeginMs = 193_800f,
            wordEndMs = l29End,
            leaveMs = l30Begin,
            lineSwitchStartMs = swStart,
            lineSwitchEndMs = swEnd,
            leaveLeadMs = AppleLyricsHighlightHooks.APPLE_SWITCH_END_LEAD_MS,
        )
        assertTrue(spec29.syncedToLineSwitch)
        assertEquals(swStart, spec29.fadeStartMs, 0.5f)
        assertEquals(swEnd, spec29.fadeEndMs, 0.5f)

        // 2) gap=750ms（t_switch=10000, window=[10000..10360]）：旧逻辑因 targetEnd(10702)>=defaultEnd(10600)
        //    跳过对齐导致拖到 10600ms，新逻辑准确对齐 [10000..10360]
        val gap750Start = AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(10_000f, 10_750f)!!
        val gap750End = AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeEndMs(10_000f, 10_750f)!!
        assertEquals(10_000f, gap750Start, 0.1f)
        assertEquals(10_360f, gap750End, 0.1f)
        val spec750 = AppleLyricsCjkHighlightEngine.resolveWordFadeWindowSpec(
            wordBeginMs = 8_500f,
            wordEndMs = 10_000f,
            leaveMs = 10_750f,
            lineSwitchStartMs = gap750Start,
            lineSwitchEndMs = gap750End,
            leaveLeadMs = AppleLyricsHighlightHooks.APPLE_SWITCH_END_LEAD_MS,
        )
        assertTrue(spec750.syncedToLineSwitch)
        assertEquals(10_000f, spec750.fadeStartMs, 0.1f)
        assertEquals(10_360f, spec750.fadeEndMs, 0.1f)

        // 3) 句中词不受切句同步影响（syncedToLineSwitch = false，保持自然 600ms）
        val midSpec = AppleLyricsCjkHighlightEngine.resolveWordFadeWindowSpec(
            wordBeginMs = 2_000f,
            wordEndMs = 3_500f,
            leaveMs = 10_750f,
            lineSwitchStartMs = gap750Start,
            lineSwitchEndMs = gap750End,
            leaveLeadMs = AppleLyricsHighlightHooks.APPLE_SWITCH_END_LEAD_MS,
        )
        assertFalse(midSpec.syncedToLineSwitch)
        assertEquals(3_500f, midSpec.fadeStartMs, 0.1f)
        assertEquals(4_100f, midSpec.fadeEndMs, 0.1f)

        // 4) 无死区切句曲线（CjkLyricsHighlightPolicy.ease）：10% 已平滑起步（无平坦顿挫），50% 已收拢约 80%，终点归零
        val at10 = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 8_500f, fallStartMs = 10_000f, phaseDurationMs = 360f,
            positionMs = 10_036.0, useSwitchCurve = true,
        )
        val at50 = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 8_500f, fallStartMs = 10_000f, phaseDurationMs = 360f,
            positionMs = 10_180.0, useSwitchCurve = true,
        )
        val at100 = AppleLyricsCjkHighlightEngine.evaluateWordEmphasis(
            riseStartMs = 8_500f, fallStartMs = 10_000f, phaseDurationMs = 360f,
            positionMs = 10_360.0, useSwitchCurve = true,
        )
        assertTrue("10% switch fall should ease immediately without dead stall (0.84..0.95), got $at10", at10 in 0.84f..0.95f)
        assertEquals(0.198f, at50, 0.02f)
        assertEquals(0f, at100, 0.0001f)
    }

    @Test
    fun `evaluateLineFrame preserves inter-character pronunciation rest gap without flash-merge or stuck translation`() {
        // 复现视频《喜欢你》场景：“像昨  天 你共 我”，因发音宽度差导致“昨”(80..160)与“天”(220..300)存在 60px 静止空隙，
        // 后续行尾“我”同样触发高光（延长整行 plan.lastEndMs）。
        val words = listOf(
            AppleLyricsCjkHighlightEngine.TimedWord("像", 2_500f, 3_000f),
            AppleLyricsCjkHighlightEngine.TimedWord("昨", 3_000f, 3_600f),
            AppleLyricsCjkHighlightEngine.TimedWord("天", 3_600f, 5_000f),
            AppleLyricsCjkHighlightEngine.TimedWord("你", 6_000f, 6_400f),
            AppleLyricsCjkHighlightEngine.TimedWord("共", 6_400f, 6_800f),
            AppleLyricsCjkHighlightEngine.TimedWord("我", 7_000f, 9_500f),
        )
        val restGap = 60f
        val slots = listOf(
            AppleLyricsCjkHighlightEngine.WordViewSlot(0, "像", 0f, 80f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(1, "昨", 80f, 160f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(2, "天", 160f + restGap, 240f + restGap, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(3, "你", 360f, 440f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(4, "共", 440f, 520f, 0f, 70f),
            AppleLyricsCjkHighlightEngine.WordViewSlot(5, "我", 560f, 640f, 0f, 70f),
        )
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = words,
            slots = slots,
            availableLeft = 0f,
            availableRight = 900f,
            segmenter = { text, _, _ ->
                when (text) {
                    "像昨天" -> listOf(0..0, 1..2)
                    "你共我" -> listOf(0..0, 1..1, 2..2)
                    else -> listOf(0 until text.length)
                }
            },
        )!!

        // 1) 刚进入“昨天”首帧（3000ms，scale==1.0）：两字不得瞬间向中间闪现合并（tx 必须为 0）。
        val atStart = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 3_000.0)
        assertEquals(0f, atStart.slots[1]?.translationX ?: 0f, 0.001f)
        assertEquals(0f, atStart.slots[2]?.translationX ?: 0f, 0.001f)

        // 2) “昨”“天”均放大中段（4400ms）：两字正常放大且原 60px 空隙精确保持、不吞并不重影。
        val atPeak = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 4_400.0)
        val zuo = atPeak.slots[1]!!
        val tian = atPeak.slots[2]!!
        assertTrue("昨 should scale up", zuo.scale > 1.05f)
        assertTrue("天 should scale up", tian.scale > 1.05f)
        val zuoRight = slots[1].centerX + zuo.translationX + slots[1].width * zuo.scale * 0.5f
        val tianLeft = slots[2].centerX + tian.translationX - slots[2].width * tian.scale * 0.5f
        assertEquals("Rest gap between 昨 and 天 must be preserved", restGap, tianLeft - zuoRight, 0.1f)

        // 3) “昨天”早已退光完成（8000ms，此时行尾“我”仍在高光窗口内）：
        //    “昨”和“天”必须回到原位（tx==0 / null），绝不粘连到整行结束再突然分开。
        val duringTailWord = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, 8_000.0)
        assertTrue(duringTailWord.anyActiveTransformOrGlow)
        assertNotNull(duringTailWord.slots[5])
        assertNull("昨 should exit active state once 昨天 finishes fading", duringTailWord.slots[1])
        assertNull("天 should exit active state once 昨天 finishes fading", duringTailWord.slots[2])
    }
}
