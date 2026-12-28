/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.view.View
import com.juren233.hle.providers.applemusic.xposed.APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurHooks
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurState
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsSupplementHooks
import com.juren233.hle.providers.applemusic.xposed.AppleMusicHookTarget
import com.juren233.hle.providers.applemusic.xposed.AppleMusicRuntimeMember
import com.juren233.hle.providers.applemusic.xposed.AppleNativeLyricTextCache
import com.juren233.hle.providers.applemusic.xposed.AppleReflection
import com.juren233.hle.providers.applemusic.xposed.appleLyricsAdapterItemViewType
import com.juren233.hle.providers.applemusic.xposed.appleLyricsChildAdapterPosition
import com.juren233.hle.providers.applemusic.xposed.ensureAppleLyricsRecyclerViewCacheSize
import com.juren233.hle.providers.applemusic.xposed.hasDuplicateNativeWordBeginOrId
import com.juren233.hle.providers.applemusic.xposed.hasSharedNativeWordBegin
import com.juren233.hle.providers.applemusic.xposed.inspectNativePronunciationWordVector
import com.juren233.hle.providers.applemusic.xposed.nativeRenderableWordBegins
import com.juren233.hle.providers.applemusic.xposed.resolveAppleLyricsChildAdapterPositionMethod
import com.juren233.hle.providers.applemusic.xposed.resolveAppleLyricsItemViewTypeMethod
import com.juren233.hle.providers.applemusic.xposed.resolveAppleRecyclerGapWorkerPrefetchMethod
import com.juren233.hle.providers.applemusic.xposed.resolveAppleRecyclerItemAnimatorIsRunningMethod
import com.juren233.hle.providers.applemusic.xposed.resolveAppleRecyclerSetItemViewCacheSizeMethod
import com.juren233.hle.providers.applemusic.xposed.sampleRawWordVectorFontText
import com.juren233.hyperlyricsenhanced.common.lyric.AppleSystemFontWeightPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(11_550f - 480f, AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(11_500f, 11_550f)!!, 0.01f)
        assertEquals(11_400f, AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(11_500f, 11_400f)!!, 0.01f)
        assertNull(AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(15_000f, 14_400f))
        assertNull(AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeStartMs(15_000f, 14_400f))
        assertEquals(25_000f, AppleLyricsHighlightHooks.resolveAppleLyricsLeaveMs(11_500f, 25_000f)!!, 0.01f)
        assertEquals(
            11_550f - 480f + 360f,
            AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeEndMs(11_500f, 11_550f)!!,
            0.01f,
        )
        assertNull(AppleLyricsHighlightHooks.resolveAppleLineSwitchFadeEndMs(11_500f, null))

        // 5b) 运行期实测切句回落曲线（delay=0ms, duration=360ms, ease）：立即温和起步，中段顺滑收拢，无 50ms 死停
        assertEquals(1f, AppleLyricsHighlightHooks.evaluateSwitchSettleFactor(0L), 0.0001f)
        val at36 = AppleLyricsHighlightHooks.evaluateSwitchSettleFactor(36L)
        assertTrue("Expected immediate gentle ease at 36ms (0.84..0.95), got $at36", at36 in 0.84f..0.95f)
        assertEquals(0.198f, AppleLyricsHighlightHooks.evaluateSwitchSettleFactor(180L), 0.02f)
        assertEquals(0f, AppleLyricsHighlightHooks.evaluateSwitchSettleFactor(360L), 0.0001f)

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

    private class WordStub(private val text: String) {
        fun getHtmlLineText(): String = text
    }

    private class PtrStub(private val target: WordStub) {
        fun get(): WordStub = target
    }

    private class WordVectorStub(private val words: List<String>) {
        var getCalls: Int = 0
        fun size(): Int = words.size
        fun get(index: Int): PtrStub {
            getCalls++
            return PtrStub(WordStub(words[index]))
        }
    }

    private fun fakeSupplementHooksWithRuntimeTarget(): AppleLyricsSupplementHooks {
        val hooks = fakeInstance(AppleLyricsSupplementHooks::class.java)
        val field = AppleLyricsSupplementHooks::class.java.getDeclaredField("lyricsRuntimeTarget").apply {
            isAccessible = true
        }
        field.set(
            hooks,
            AppleMusicHookTarget(
                className = "stub.Lyrics",
                methodName = "stub",
                parameterCount = 0,
                runtimeMemberNames = mapOf(
                    AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_SIZE_METHOD to "size",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD to "get",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD to "get",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD to "getHtmlLineText",
                ),
            ),
        )
        return hooks
    }

    @Test
    fun `isMaskFeatherIntersectingWord skips unrelated steady sweeps while preserving feather and dimming`() {
        // 完全未到达（全暗）或完全扫过（全亮）：不触发无关 mask.positions 哈希重绘
        assertFalse(AppleLyricsHighlightHooks.isMaskFeatherIntersectingWord(0f, 0f, 0f, 0f, 0f))
        assertFalse(AppleLyricsHighlightHooks.isMaskFeatherIntersectingWord(1f, 1f, 1f, 1f, 1f))
        // 30dp 羽化前沿正在扫过该发光词：必须保持 120Hz 连续更新
        assertTrue(AppleLyricsHighlightHooks.isMaskFeatherIntersectingWord(1f, 0.8f, 0.5f, 0.2f, 0f))
        assertTrue(AppleLyricsHighlightHooks.isMaskFeatherIntersectingWord(1f, 1f, 1f, 0.9f, 0.4f))
        // 句末 kka$o 淡暗期间（整词均匀在 0..1 中间态）：保持追踪不漏帧
        assertTrue(AppleLyricsHighlightHooks.isMaskFeatherIntersectingWord(0.6f, 0.6f, 0.6f, 0.6f, 0.6f))
    }

    @Test
    fun `sampleRawWordVectorFontText short-circuits without traversing whole line while preserving policy`() {
        val hooks = fakeSupplementHooksWithRuntimeTarget()

        // 1) 跟随系统字体（needCjkCheck=false）：在长英文行上命中首个非空词即止步（仅 1 次 get）
        val englishVec = WordVectorStub(List(30) { idx -> if (idx == 0) "Hello" else "word$idx" })
        val engSample = hooks.sampleRawWordVectorFontText(englishVec, needCjkCheck = false)
        assertEquals("Hello", engSample)
        assertEquals(1, englishVec.getCalls)
        assertTrue(AppleSystemFontWeightPolicy.shouldReplaceTextContent(engSample))

        // 2) 仅跟随字重（needCjkCheck=true）：中英混排命中首个 CJK 词即止步，不扫剩余 20 个词
        val mixedVec = WordVectorStub(listOf(" ", "Intro", "夜", "色", "很", "美", "tail1", "tail2"))
        val mixedSample = hooks.sampleRawWordVectorFontText(mixedVec, needCjkCheck = true)
        assertEquals("夜", mixedSample)
        assertEquals(3, mixedVec.getCalls)
        assertTrue(AppleSystemFontWeightPolicy.shouldUseSystemCjkFallback(mixedSample))

        // 3) 纯英文 + needCjkCheck=true：确认无 CJK 后返回首个非空词，与整行策略判定一致
        val latinOnlyVec = WordVectorStub(listOf("   ", "Die", "With", "A", "Smile"))
        val latinSample = hooks.sampleRawWordVectorFontText(latinOnlyVec, needCjkCheck = true)
        assertEquals("Die", latinSample)
        assertEquals(5, latinOnlyVec.getCalls)
        assertFalse(AppleSystemFontWeightPolicy.shouldUseSystemCjkFallback(latinSample))
    }

    private class RichWordStub(
        private val text: String,
        private val begin: Int,
        private val wordId: Int,
        private val ws: Boolean = false,
    ) {
        var textCalls: Int = 0
        fun getHtmlLineText(): String {
            textCalls++
            return text
        }
        fun getBegin(): Int = begin
        fun getWordId(): Int = wordId
        fun isWhitespace(): Boolean = ws
    }

    private class RichPtrStub(private val target: RichWordStub) {
        fun get(): RichWordStub = target
    }

    private class RichWordVectorStub(private val words: List<RichWordStub>) {
        var getCalls: Int = 0
        fun size(): Int = words.size
        fun get(index: Long): RichPtrStub {
            getCalls++
            return RichPtrStub(words[index.toInt()])
        }
    }

    @Test
    fun `single-pass pronunciation vector inspection and duplicate begin checks preserve semantics and short-circuit`() {
        val hooks = fakeInstance(AppleLyricsSupplementHooks::class.java)
        val field = AppleLyricsSupplementHooks::class.java.getDeclaredField("lyricsRuntimeTarget").apply {
            isAccessible = true
        }
        field.set(
            hooks,
            AppleMusicHookTarget(
                className = "stub.Lyrics",
                methodName = "stub",
                parameterCount = 0,
                runtimeMemberNames = mapOf(
                    AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_SIZE_METHOD to "size",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD to "get",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD to "get",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD to "getHtmlLineText",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD to "getBegin",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_WORD_ID_METHOD to "getWordId",
                    AppleMusicRuntimeMember.LYRICS_NATIVE_WHITESPACE_METHOD to "isWhitespace",
                ),
            ),
        )

        val vec = RichWordVectorStub(
            listOf(
                RichWordStub("hei ", 1000, 1),
                RichWordStub(" ", 1000, 2, ws = true),
                RichWordStub("fun ", 1500, 3),
                RichWordStub("nei", 2000, 4),
            ),
        )
        val summary = hooks.inspectNativePronunciationWordVector(vec)
        assertEquals("hei  fun nei", summary.rawText)
        assertEquals(listOf(1000, 1500, 2000), summary.renderableBegins)
        assertEquals(4, vec.getCalls)

        // 重复 begin 在第 2 项立即短路，不扫剩余元素
        vec.getCalls = 0
        assertTrue(hooks.hasSharedNativeWordBegin(vec))
        assertEquals(2, vec.getCalls)

        val distinctVec = RichWordVectorStub(
            listOf(
                RichWordStub("hei", 1000, 1),
                RichWordStub("fun", 1500, 2),
                RichWordStub("nei", 2000, 3),
            ),
        )
        assertFalse(hooks.hasSharedNativeWordBegin(distinctVec))
        assertFalse(hooks.hasDuplicateNativeWordBeginOrId(distinctVec))

        // 含多个空白词（begin == -1 占位）时，hasDuplicateNativeWordBeginOrId 必须忽略负 begin 占位，
        // 避免误触发 Debug 诊断转储并白跑 14 次 getHtmlLineText JNI；
        // 同时 inspectNativePronunciationWordVector 跳过空白词的 getHtmlLineText，
        // nativeRenderableWordBegins 在具备 isWhitespace() 时全程零调用 getHtmlLineText。
        val ws1 = RichWordStub(" ", -1, 10, ws = true)
        val ws2 = RichWordStub(" ", -1, 12, ws = true)
        val w1 = RichWordStub("tin ", 1000, 9)
        val w2 = RichWordStub("hung ", 1500, 11)
        val w3 = RichWordStub("mut", 2000, 13)
        val spacedVec = RichWordVectorStub(listOf(w1, ws1, w2, ws2, w3))

        assertFalse(hooks.hasSharedNativeWordBegin(spacedVec))
        assertFalse(hooks.hasDuplicateNativeWordBeginOrId(spacedVec))
        assertEquals(listOf(1000, 1500, 2000), hooks.nativeRenderableWordBegins(spacedVec))
        assertEquals(0, w1.textCalls)
        assertEquals(0, w2.textCalls)
        assertEquals(0, w3.textCalls)
        assertEquals(0, ws1.textCalls)
        assertEquals(0, ws2.textCalls)

        val spacedSummary = hooks.inspectNativePronunciationWordVector(spacedVec)
        assertEquals("tin  hung  mut", spacedSummary.rawText)
        assertEquals(listOf(1000, 1500, 2000), spacedSummary.renderableBegins)
        assertEquals(0, ws1.textCalls)
        assertEquals(0, ws2.textCalls)
        assertEquals(1, w1.textCalls)

        // 非 Pointer 桩对象不命中 AppleNativeLyricTextCache，packKey 跨 slot 互不碰撞
        assertEquals(0L, AppleNativeLyricTextCache.pointerAddress(w1))
        assertSame(AppleNativeLyricTextCache.MISS, AppleNativeLyricTextCache.getRawOrMiss(w1, AppleNativeLyricTextCache.SLOT_WORD_HTML))
        val k0 = AppleNativeLyricTextCache.packKey(0x0000_007A_1234_5678L, AppleNativeLyricTextCache.SLOT_WORD_HTML)
        val k1 = AppleNativeLyricTextCache.packKey(0x0000_007A_1234_5678L, AppleNativeLyricTextCache.SLOT_LINE_HTML)
        val k3 = AppleNativeLyricTextCache.packKey(0x0000_007A_1234_5678L, AppleNativeLyricTextCache.SLOT_LINE_PRON_HTML)
        assertTrue(k0 != k1 && k1 != k3 && k0 != k3)
    }

    private class FakeFlingerRunnable : Runnable {
        override fun run() = Unit
    }

    private class FakeGapWorkerRunnable : Runnable {
        override fun run() = Unit

        companion object {
            var lastPosition: Int = -1
            var lastDeadline: Long = -1L

            @JvmStatic
            fun c(rv: FakePrefetchRecyclerStub, position: Int, deadlineNs: Long): Any {
                lastPosition = position
                lastDeadline = deadlineNs
                return "holder:$position"
            }
        }
    }

    private open class FakePrefetchRecyclerStub : View(null) {
        @JvmField
        var flinger: FakeFlingerRunnable? = null

        @JvmField
        var worker: FakeGapWorkerRunnable? = null

        var configuredCacheSize: Int = -1
        var setCacheCalls: Int = 0

        fun setItemViewCacheSize(size: Int) {
            configuredCacheSize = size
            setCacheCalls++
        }
    }

    private class FakePrefetchRecyclerSubclass : FakePrefetchRecyclerStub()

    private abstract class ObfuscatedItemAnimatorBase {
        abstract fun e(holder: Any)
        abstract fun g(): Boolean
    }

    private class ObfuscatedItemAnimatorImpl(private val running: Boolean) : ObfuscatedItemAnimatorBase() {
        override fun e(holder: Any) = Unit
        override fun g(): Boolean = running
    }

    private class NamedItemAnimatorStub(private val running: Boolean) {
        fun isRunning(): Boolean = running
    }

    @Test
    fun `recycler view cache boost and structural GapWorker and ItemAnimator resolution work across subclasses`() {
        val hooks = fakeBlurHooksWithState()
        val rv = fakeInstance(FakePrefetchRecyclerSubclass::class.java)

        val cacheMethod = resolveAppleRecyclerSetItemViewCacheSizeMethod(rv.javaClass)
        assertNotNull(cacheMethod)
        assertSame(cacheMethod, resolveAppleRecyclerSetItemViewCacheSizeMethod(rv.javaClass))

        hooks.ensureAppleLyricsRecyclerViewCacheSize(rv)
        hooks.ensureAppleLyricsRecyclerViewCacheSize(rv)
        assertEquals(APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE, rv.configuredCacheSize)
        assertEquals(1, rv.setCacheCalls)

        val prefetchMethod = resolveAppleRecyclerGapWorkerPrefetchMethod(rv.javaClass)
        assertNotNull(prefetchMethod)
        assertSame(prefetchMethod, resolveAppleRecyclerGapWorkerPrefetchMethod(rv.javaClass))
        FakeGapWorkerRunnable.lastPosition = -1
        FakeGapWorkerRunnable.lastDeadline = -1L
        assertEquals("holder:12", prefetchMethod!!.invoke(null, rv, 12, Long.MAX_VALUE))
        assertEquals(12, FakeGapWorkerRunnable.lastPosition)
        assertEquals(Long.MAX_VALUE, FakeGapWorkerRunnable.lastDeadline)

        val namedRunning = resolveAppleRecyclerItemAnimatorIsRunningMethod(NamedItemAnimatorStub::class.java)
        assertNotNull(namedRunning)
        assertEquals(true, namedRunning!!.invoke(NamedItemAnimatorStub(true)))
        assertEquals(false, namedRunning.invoke(NamedItemAnimatorStub(false)))

        val obfuscatedRunning = resolveAppleRecyclerItemAnimatorIsRunningMethod(ObfuscatedItemAnimatorImpl::class.java)
        assertNotNull(obfuscatedRunning)
        assertEquals(true, obfuscatedRunning!!.invoke(ObfuscatedItemAnimatorImpl(true)))
        assertEquals(false, obfuscatedRunning.invoke(ObfuscatedItemAnimatorImpl(false)))
    }
}
