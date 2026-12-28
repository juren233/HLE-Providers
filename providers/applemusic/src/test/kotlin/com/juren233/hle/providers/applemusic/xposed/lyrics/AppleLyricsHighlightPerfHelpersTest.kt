/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.view.View
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurHooks
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurState
import com.juren233.hle.providers.applemusic.xposed.AppleReflection
import com.juren233.hle.providers.applemusic.xposed.appleLyricsAdapterItemViewType
import com.juren233.hle.providers.applemusic.xposed.appleLyricsChildAdapterPosition
import com.juren233.hle.providers.applemusic.xposed.resolveAppleLyricsChildAdapterPositionMethod
import com.juren233.hle.providers.applemusic.xposed.resolveAppleLyricsItemViewTypeMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class AppleLyricsHighlightPerfHelpersTest {

    private fun <T> fakeInstance(clazz: Class<T>): T {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null) as Unsafe
        @Suppress("UNCHECKED_CAST")
        return unsafe.allocateInstance(clazz) as T
    }

    private fun fakeBlurHooksWithState(): AppleLyricsBlurHooks {
        val hooks = fakeInstance(AppleLyricsBlurHooks::class.java)
        val field = AppleLyricsBlurHooks::class.java.getDeclaredField("blurState").apply {
            isAccessible = true
        }
        field.set(hooks, AppleLyricsBlurState())
        return hooks
    }

    private open class NamedPositionRecyclerStub : View(null) {
        var calls: Int = 0

        @Suppress("UNUSED_PARAMETER")
        fun getChildAdapterPosition(child: View): Int {
            calls++
            return 7
        }
    }

    private class StaticObfuscatedRecyclerStub : View(null) {
        companion object {
            var calls: Int = 0

            @JvmStatic
            @Suppress("UNUSED_PARAMETER")
            fun a(child: View): Int {
                calls++
                return 12
            }
        }
    }

    private class NoPositionMethodRecyclerStub : View(null)

    private class NamedItemViewTypeAdapterStub {
        var calls: Int = 0

        fun getItemViewType(position: Int): Int {
            calls++
            return if (position == 3) 2 else 0
        }
    }

    private class MissingItemViewTypeAdapterStub

    private class IntIndexedVectorStub {
        var calls: Int = 0
        fun get(index: Int): String {
            calls++
            return "int:$index"
        }
    }

    private class LongIndexedVectorStub {
        var calls: Int = 0
        fun get(index: Long): String {
            calls++
            return "long:$index"
        }
    }

    private class NoIndexedMethodStub

    @Test
    fun `AppleReflection callIndexed dispatches int and long overloads without throwing`() {
        val intVec = IntIndexedVectorStub()
        assertEquals("int:0", AppleReflection.callIndexed(intVec, "get", 0))
        assertEquals("int:5", AppleReflection.callIndexed(intVec, "get", 5))
        assertEquals(2, intVec.calls)

        val longVec = LongIndexedVectorStub()
        assertEquals("long:1", AppleReflection.callIndexed(longVec, "get", 1))
        assertEquals("long:9", AppleReflection.callIndexed(longVec, "get", 9))
        assertEquals(2, longVec.calls)

        val missing = NoIndexedMethodStub()
        val firstErr = runCatching { AppleReflection.callIndexed(missing, "get", 0) }.exceptionOrNull()
        val secondErr = runCatching { AppleReflection.callIndexed(missing, "get", 1) }.exceptionOrNull()
        assertTrue(firstErr is NoSuchMethodException)
        assertTrue(secondErr is NoSuchMethodException)
    }

    @Test
    fun `quantizeGlowAlpha preserves exact continuous 0 to 128 range matching native Apple Music glow`() {
        assertEquals(0, AppleLyricsHighlightHooks.quantizeGlowAlpha(-10))
        assertEquals(0, AppleLyricsHighlightHooks.quantizeGlowAlpha(0))
        assertEquals(1, AppleLyricsHighlightHooks.quantizeGlowAlpha(1))
        assertEquals(6, AppleLyricsHighlightHooks.quantizeGlowAlpha(6))
        assertEquals(17, AppleLyricsHighlightHooks.quantizeGlowAlpha(17))
        assertEquals(64, AppleLyricsHighlightHooks.quantizeGlowAlpha(64))
        assertEquals(121, AppleLyricsHighlightHooks.quantizeGlowAlpha(121))
        assertEquals(127, AppleLyricsHighlightHooks.quantizeGlowAlpha(127))
        assertEquals(128, AppleLyricsHighlightHooks.quantizeGlowAlpha(128))
        assertEquals(128, AppleLyricsHighlightHooks.quantizeGlowAlpha(200))
    }

    @Test
    fun `appleLyricsAdapterItemViewType caches method without throwing on repeated lookups`() {
        val hooks = fakeBlurHooksWithState()
        val namedAdapter = NamedItemViewTypeAdapterStub()
        val first = hooks.resolveAppleLyricsItemViewTypeMethod(namedAdapter)
        assertNotNull(first)
        assertSame(first, hooks.resolveAppleLyricsItemViewTypeMethod(namedAdapter))
        assertEquals(0, hooks.appleLyricsAdapterItemViewType(namedAdapter, 1))
        assertEquals(2, hooks.appleLyricsAdapterItemViewType(namedAdapter, 3))
        assertEquals(2, namedAdapter.calls)

        val missingAdapter = MissingItemViewTypeAdapterStub()
        assertNull(hooks.resolveAppleLyricsItemViewTypeMethod(missingAdapter))
        assertNull(hooks.appleLyricsAdapterItemViewType(missingAdapter, 0))
    }

    @Test
    fun `forEachHdrSliceRun preserves smooth exact alpha while coalescing flat runs and capping slices`() {
        val runs = mutableListOf<Triple<Float, Float, Int>>()
        val calls = AppleLyricsHighlightHdrRenderer.forEachHdrSliceRun(
            clipMinX = 0f,
            clipMaxX = 120f,
            localLeft = 0f,
            localRight = 120f,
            alphaAtLocalX = { x ->
                when {
                    x < 30f -> 0
                    x < 90f -> 128 // 连续平坦区合并为单个 run
                    else -> 255
                }
            },
            onRun = { l, r, a -> runs += Triple(l, r, a) },
        )
        assertEquals(2, calls)
        assertEquals(2, runs.size)
        assertEquals(128, runs[0].third)
        assertEquals(255, runs[1].third)
        assertEquals(runs[0].second, runs[1].first, 0.01f)
        assertEquals(120f, runs[1].second, 0.01f)

        // 验证相邻 1 级 alpha 变化不再被步长 4 粗量化合并成阶梯
        val gradRuns = mutableListOf<Triple<Float, Float, Int>>()
        AppleLyricsHighlightHdrRenderer.forEachHdrSliceRun(
            clipMinX = 0f,
            clipMaxX = 16f,
            localLeft = 0f,
            localRight = 16f,
            alphaAtLocalX = { x -> (100 + (x / 4f).toInt()).coerceIn(0, 255) },
            onRun = { l, r, a -> gradRuns += Triple(l, r, a) },
        )
        assertEquals(listOf(100, 101, 102, 103), gradRuns.map { it.third })

        // 验证超长文本受 MAX_HDR_FEATHER_SLICES 限制
        var sampled = 0
        val cappedCalls = AppleLyricsHighlightHdrRenderer.forEachHdrSliceRun(
            clipMinX = 0f,
            clipMaxX = 1000f,
            localLeft = 0f,
            localRight = 1000f,
            alphaAtLocalX = { _ ->
                sampled++
                (sampled * 3).coerceAtMost(255)
            },
            onRun = { _, _, _ -> },
        )
        assertEquals(AppleLyricsHighlightHdrRenderer.MAX_HDR_FEATHER_SLICES, sampled)
        assertTrue(cappedCalls <= AppleLyricsHighlightHdrRenderer.MAX_HDR_FEATHER_SLICES)
    }

    @Test
    fun `appleLyricsChildAdapterPosition caches instance method and static obfuscated fallback`() {
        val hooks = fakeBlurHooksWithState()
        val child = fakeInstance(View::class.java)

        val namedRv = fakeInstance(NamedPositionRecyclerStub::class.java)
        val firstNamedMethod = hooks.resolveAppleLyricsChildAdapterPositionMethod(namedRv.javaClass)
        assertNotNull(firstNamedMethod)
        assertSame(firstNamedMethod, hooks.blurState.childAdapterPositionMethod(namedRv.javaClass))
        assertEquals(7, hooks.appleLyricsChildAdapterPosition(namedRv, child))
        assertEquals(7, hooks.appleLyricsChildAdapterPosition(namedRv, child))
        assertEquals(2, namedRv.calls)

        StaticObfuscatedRecyclerStub.calls = 0
        val staticRv = fakeInstance(StaticObfuscatedRecyclerStub::class.java)
        val firstStaticMethod = hooks.resolveAppleLyricsChildAdapterPositionMethod(staticRv.javaClass)
        assertNotNull(firstStaticMethod)
        assertSame(firstStaticMethod, hooks.blurState.childAdapterPositionMethod(staticRv.javaClass))
        assertEquals(12, hooks.appleLyricsChildAdapterPosition(staticRv, child))
        assertEquals(12, hooks.appleLyricsChildAdapterPosition(staticRv, child))
        assertEquals(2, StaticObfuscatedRecyclerStub.calls)

        val missingRv = fakeInstance(NoPositionMethodRecyclerStub::class.java)
        assertNull(hooks.resolveAppleLyricsChildAdapterPositionMethod(missingRv.javaClass))
        assertEquals(-1, hooks.appleLyricsChildAdapterPosition(missingRv, child))
        assertEquals(-1, hooks.appleLyricsChildAdapterPosition(missingRv, child))
    }

    @Test
    fun `outgoing position tracking and settle curve smoothly shrink departing line without hard snap`() {
        // 1) 句末进入间奏（active: [11] -> []）：11 立即被标记为 outgoing，不再等到位移结束模糊启动才硬切
        val preInterludeOutgoing = AppleLyricsHighlightHooks.resolveOutgoingPositions(
            previousActive = setOf(11),
            currentActive = emptySet(),
            previousOutgoing = emptySet(),
        )
        assertEquals(setOf(11), preInterludeOutgoing)

        // 2) 正常切行（active: [10] -> [11]）：10 立即进入 outgoing；若用户回跳到 10，outgoing 立即清除
        val lineSwitchOutgoing = AppleLyricsHighlightHooks.resolveOutgoingPositions(
            previousActive = setOf(10),
            currentActive = setOf(11),
            previousOutgoing = emptySet(),
        )
        assertEquals(setOf(10), lineSwitchOutgoing)
        val seekBackOutgoing = AppleLyricsHighlightHooks.resolveOutgoingPositions(
            previousActive = setOf(11),
            currentActive = setOf(10),
            previousOutgoing = lineSwitchOutgoing,
        )
        assertEquals(setOf(11), seekBackOutgoing)

        // 3) 缩放回落时长：满 1.14x 在 320ms 内完成，小残余按比例平滑缩短但不低于 60%（192ms）
        val fullDuration = AppleLyricsHighlightHooks.resolveOutgoingScaleSettleDurationMs(0.14f)
        assertEquals(AppleLyricsHighlightHooks.OUTGOING_SCALE_SETTLE_DURATION_MS, fullDuration)
        val tinyResidualDuration = AppleLyricsHighlightHooks.resolveOutgoingScaleSettleDurationMs(0.03f)
        assertTrue("Small residual should stay smooth (>=180ms and <$fullDuration ms), got $tinyResidualDuration", tinyResidualDuration in 180L until fullDuration)

        // 4) 回落因子采用 C2 smootherStep：起点温和（1/4 处 >0.85，中点 0.5），严格单调递减到 0.0
        assertEquals(1f, AppleLyricsHighlightHooks.evaluateOutgoingSettleFactor(0L, fullDuration), 0.0001f)
        val quarter = AppleLyricsHighlightHooks.evaluateOutgoingSettleFactor(fullDuration / 4, fullDuration)
        val half = AppleLyricsHighlightHooks.evaluateOutgoingSettleFactor(fullDuration / 2, fullDuration)
        val threeQuarter = AppleLyricsHighlightHooks.evaluateOutgoingSettleFactor((fullDuration * 3) / 4, fullDuration)
        assertTrue("Expected gentle C2 start (>0.85) and strict monotonic settle: 1 > $quarter > $half > $threeQuarter > 0",
            quarter > 0.85f && 1f > quarter && quarter > half && half > threeQuarter && threeQuarter > 0f)
        assertEquals(0.5f, half, 0.01f)
        assertEquals(0f, AppleLyricsHighlightHooks.evaluateOutgoingSettleFactor(fullDuration, fullDuration), 0.0001f)
        assertEquals(0f, AppleLyricsHighlightHooks.evaluateOutgoingSettleFactor(fullDuration + 50L, fullDuration), 0.0001f)

        // 5) Apple Music 切句同步时机：
        //    - 常规连句及 <=150ms 轻微气口重叠直接对齐 nextLineBegin，起点对齐 t_switch + 50ms；
        //    - >150ms 双行明显重叠合唱与曲末返回 null，不提前压扁；
        //    - 切句偏移量复现 Apple Music 480..750ms 线性插值公式。
        assertEquals(480f, AppleLyricsHighlightHooks.resolveAppleLineSwitchOffsetMs(10_000f, 10_050f), 0.01f)
        assertEquals(480f, AppleLyricsHighlightHooks.resolveAppleLineSwitchOffsetMs(10_000f, 10_200f), 0.01f)
        assertEquals(615f, AppleLyricsHighlightHooks.resolveAppleLineSwitchOffsetMs(10_000f, 10_475f), 0.5f)
        assertEquals(750f, AppleLyricsHighlightHooks.resolveAppleLineSwitchOffsetMs(10_000f, 10_750f), 0.01f)
        assertEquals(750f, AppleLyricsHighlightHooks.resolveAppleLineSwitchOffsetMs(10_000f, 25_000f), 0.01f)

        assertNull(AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(11_500f, null))
        assertNull(AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(11_500f, null))
        assertEquals(11_550f, AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(11_500f, 11_550f)!!, 0.01f)
        assertEquals(11_550f - 480f + 50f, AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(11_500f, 11_550f)!!, 0.01f)
        assertEquals(11_400f, AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(11_500f, 11_400f)!!, 0.01f)
        assertNull(AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(15_000f, 14_400f))
        assertNull(AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(15_000f, 14_400f))
        assertEquals(25_000f, AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(11_500f, 25_000f)!!, 0.01f)

        // 6) HDR 随模糊半径平滑衰减，替代 0.5px 一刀切
        assertEquals(1f, AppleLyricsHighlightHooks.resolveBlurHdrAttenuation(0f), 0.0001f)
        assertEquals(1f, AppleLyricsHighlightHooks.resolveBlurHdrAttenuation(0.5f), 0.0001f)
        val midBlur = AppleLyricsHighlightHooks.resolveBlurHdrAttenuation(2.25f)
        assertEquals(0.5f, midBlur, 0.01f)
        assertEquals(0f, AppleLyricsHighlightHooks.resolveBlurHdrAttenuation(4.0f), 0.0001f)
        assertEquals(0f, AppleLyricsHighlightHooks.resolveBlurHdrAttenuation(10.0f), 0.0001f)

        // 7) 滑动歌词（blurSuspendedForScroll=true）期间：当前唱段行保持活跃高光与 HDR 跟随；
        //    间奏/无活跃行时不把因滚动去模糊的行误判为活跃行。
        assertTrue(
            AppleLyricsHighlightHooks.resolveRowActiveForHighlight(
                rowVisible = true,
                isKnownOutgoing = false,
                adapterPos = 12,
                activePositions = setOf(12),
                blurSuspendedForScroll = true,
                isRowActivelyBlurred = { false },
            ),
        )
        assertEquals(
            false,
            AppleLyricsHighlightHooks.resolveRowActiveForHighlight(
                rowVisible = true,
                isKnownOutgoing = false,
                adapterPos = 13,
                activePositions = setOf(12),
                blurSuspendedForScroll = true,
                isRowActivelyBlurred = { false },
            ),
        )
        assertEquals(
            false,
            AppleLyricsHighlightHooks.resolveRowActiveForHighlight(
                rowVisible = true,
                isKnownOutgoing = false,
                adapterPos = 12,
                activePositions = emptySet(),
                blurSuspendedForScroll = true,
                isRowActivelyBlurred = { false },
            ),
        )
        assertTrue(
            AppleLyricsHighlightHooks.resolveRowActiveForHighlight(
                rowVisible = true,
                isKnownOutgoing = false,
                adapterPos = 12,
                activePositions = emptySet(),
                blurSuspendedForScroll = false,
                isRowActivelyBlurred = { false },
            ),
        )
    }
}
