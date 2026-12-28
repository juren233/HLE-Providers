/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.Companion.buildTakeoverCurve
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.Companion.computeGradientPositions
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.Companion.evaluateTakeoverCurve
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.Companion.isAppleCjkSplitText
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.Companion.isFractionInProgress
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.Companion.isFractionMovingForwardOrEqual
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.FlexSlotTiming
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleLyricsCjkKaraokeFillHooks.TakeoverCurve
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleLyricsCjkKaraokeFillHooksTest {

    @Test
    fun `isAppleCjkSplitText matches Apple kka j0 blocks only`() {
        assertTrue(isAppleCjkSplitText("你"))
        assertTrue(isAppleCjkSplitText("喜欢，"))
        assertTrue(isAppleCjkSplitText("あ"))
        assertTrue(isAppleCjkSplitText("カタカナ"))
        assertFalse(isAppleCjkSplitText("Hello"))
        assertFalse(isAppleCjkSplitText("사랑"))
        assertFalse(isAppleCjkSplitText("   "))
        assertFalse(isAppleCjkSplitText(""))
        assertFalse(isAppleCjkSplitText(null))
    }

    @Test
    fun `computeGradientPositions matches Apple kka j0 k0 i0`() {
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f), computeGradientPositions(0f, 0.08f, isRtl = false), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 1f, 1f, 1f), computeGradientPositions(1f, 0.08f, isRtl = false), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 0.42f, 0.50f, 1f), computeGradientPositions(0.50f, 0.08f, isRtl = false), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 0.96f, 1f, 1f), computeGradientPositions(1.04f, 0.08f, isRtl = false), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 1f, 1f, 1f), computeGradientPositions(1.08f, 0.08f, isRtl = false), 1e-5f)

        assertArrayEquals(floatArrayOf(0f, 1f, 1f, 1f), computeGradientPositions(0f, 0.08f, isRtl = true), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f), computeGradientPositions(1f, 0.08f, isRtl = true), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 0.40f, 0.48f, 1f), computeGradientPositions(0.40f, 0.08f, isRtl = true), 1e-5f)
        assertArrayEquals(floatArrayOf(0f, 0f, 0.04f, 1f), computeGradientPositions(-0.04f, 0.08f, isRtl = true), 1e-5f)
    }

    @Test
    fun `buildTakeoverCurve holds when mask already reached text end`() {
        val curve = buildTakeoverCurve(
            startFraction = 0.59f,
            textEndFraction = 0.59f,
            featherFraction = 0.09f,
            isRtl = false,
            fMax = 1000f,
            nowUptimeMs = 5000L,
            lastWordStartUptimeMs = 4500L,
            lastWordDurationMs = 500,
            lastWordIsLineEnd = true,
            lastWordStartFraction = 0.40f,
            flexSlots = emptyList(),
            nowWordTimeMs = Float.NaN,
        )
        assertEquals(TakeoverCurve.Hold, curve)
    }

    @Test
    fun `buildTakeoverCurve preserves exact remaining duration when last word already started`() {
        val curve = buildTakeoverCurve(
            startFraction = 0.48f,
            textEndFraction = 0.59f,
            featherFraction = 0.09f,
            isRtl = false,
            fMax = 1000f,
            nowUptimeMs = 5200L,
            lastWordStartUptimeMs = 5000L,
            lastWordDurationMs = 600,
            lastWordIsLineEnd = true,
            lastWordStartFraction = 0.40f,
            flexSlots = emptyList(),
            nowWordTimeMs = Float.NaN,
        ) as TakeoverCurve.Piecewise

        assertEquals(400f, curve.totalDurationMs, 0.5f)
        assertEquals(0.48f, evaluateTakeoverCurve(curve, 0f), 1e-4f)
        assertEquals(0.535f, evaluateTakeoverCurve(curve, 200f), 1e-4f)
        assertEquals(0.59f, evaluateTakeoverCurve(curve, 400f), 1e-4f)
        assertEquals(0.59f, evaluateTakeoverCurve(curve, 600f), 1e-4f)
    }

    @Test
    fun `buildTakeoverCurve advances piecewise through trailing unstarted CJK words with gap`() {
        // "慢慢喜欢你" 5 字各 100px，容器 1000px，feather = 90px (0.09)，textEndFraction = 0.59。
        // 切句发生在第 4 字 "欢" 唱到 88% (frac = 0.388)，之后有 50ms 气口再唱尾字 "你" (350ms)。
        val slots = listOf(
            FlexSlotTiming(beginMs = 1000f, endMs = 1300f, restLeft = 0f, restRight = 100f),
            FlexSlotTiming(beginMs = 1300f, endMs = 1600f, restLeft = 100f, restRight = 200f),
            FlexSlotTiming(beginMs = 1600f, endMs = 1900f, restLeft = 200f, restRight = 300f),
            FlexSlotTiming(beginMs = 1900f, endMs = 2150f, restLeft = 300f, restRight = 400f),
            FlexSlotTiming(beginMs = 2200f, endMs = 2550f, restLeft = 400f, restRight = 500f),
        )

        val curve = buildTakeoverCurve(
            startFraction = 0.388f,
            textEndFraction = 0.59f,
            featherFraction = 0.09f,
            isRtl = false,
            fMax = 1000f,
            nowUptimeMs = 5000L,
            lastWordStartUptimeMs = 4780L,
            lastWordDurationMs = 250,
            lastWordIsLineEnd = false,
            lastWordStartFraction = 0.30f,
            flexSlots = slots,
            nowWordTimeMs = 2120f,
        ) as TakeoverCurve.Piecewise

        // impliedNowMs = 1900 + 0.88 * 250 = 2120ms -> 距 "欢" 结束 30ms，距 "你" 开始 80ms，距 "你" 结束 430ms。
        assertEquals(430f, curve.totalDurationMs, 1f)
        assertEquals(0.388f, evaluateTakeoverCurve(curve, 0f), 1e-4f)
        assertEquals(0.400f, evaluateTakeoverCurve(curve, 30f), 1e-4f)
        // 气口期间 (30ms..80ms) 停在 0.400 不偷跑。
        assertEquals(0.400f, evaluateTakeoverCurve(curve, 55f), 1e-4f)
        assertEquals(0.400f, evaluateTakeoverCurve(curve, 80f), 1e-4f)
        // 尾字 "你" 中点 (80 + 175 = 255ms) 位于 0.400..0.590 中点 0.495。
        assertEquals(0.495f, evaluateTakeoverCurve(curve, 255f), 1e-3f)
        assertEquals(0.590f, evaluateTakeoverCurve(curve, 430f), 1e-4f)
    }

    @Test
    fun `buildTakeoverCurve fallback targets textEndFraction instead of container right edge`() {
        val curve = buildTakeoverCurve(
            startFraction = 0.38f,
            textEndFraction = 0.58f,
            featherFraction = 0.08f,
            isRtl = false,
            fMax = 1000f,
            nowUptimeMs = 5200L,
            lastWordStartUptimeMs = 5000L,
            lastWordDurationMs = 250,
            lastWordIsLineEnd = false,
            lastWordStartFraction = 0.30f,
            flexSlots = emptyList(),
            nowWordTimeMs = Float.NaN,
        ) as TakeoverCurve.Piecewise

        // 最近 200ms 推进了 0.08，剩余 0.20 -> 按速度估算约 500ms，目标为 0.58 而非 1.08。
        assertEquals(500f, curve.totalDurationMs, 1f)
        assertEquals(0.58f, curve.endFraction, 1e-4f)
        assertEquals(0.48f, evaluateTakeoverCurve(curve, 250f), 1e-3f)
    }

    @Test
    fun `isFractionInProgress and direction helpers handle LTR and RTL`() {
        assertTrue(isFractionInProgress(0.5f, 0.08f, isRtl = false))
        assertFalse(isFractionInProgress(0f, 0.08f, isRtl = false))
        assertFalse(isFractionInProgress(1.08f, 0.08f, isRtl = false))

        assertTrue(isFractionInProgress(0.5f, 0.08f, isRtl = true))
        assertFalse(isFractionInProgress(1f, 0.08f, isRtl = true))
        assertFalse(isFractionInProgress(-0.08f, 0.08f, isRtl = true))

        assertTrue(isFractionMovingForwardOrEqual(0.55f, 0.50f, isRtl = false))
        assertFalse(isFractionMovingForwardOrEqual(0.20f, 0.50f, isRtl = false))
        assertTrue(isFractionMovingForwardOrEqual(0.45f, 0.50f, isRtl = true))
        assertFalse(isFractionMovingForwardOrEqual(0.80f, 0.50f, isRtl = true))
    }
}
