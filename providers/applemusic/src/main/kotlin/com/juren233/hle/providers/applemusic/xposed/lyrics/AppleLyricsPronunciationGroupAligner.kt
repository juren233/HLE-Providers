/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.juren233.hle.providers.applemusic.xposed.AppleLyricTextTransform
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurHooks
import com.juren233.hle.providers.applemusic.xposed.AppleMusicHookPoint
import com.juren233.hle.providers.applemusic.xposed.AppleMusicProviderRuntime
import com.juren233.hle.providers.applemusic.xposed.AppleMusicRuntimeMember
import com.juren233.hle.providers.applemusic.xposed.AppleNativeLyricTextCache
import com.juren233.hle.providers.applemusic.xposed.AppleProviderEnvironment
import com.juren233.hle.providers.applemusic.xposed.AppleReflection
import com.juren233.hle.providers.applemusic.xposed.ProviderLogger
import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import java.io.Serializable
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 纯 Kotlin 的发音垂直分组合并规划器（无 Android View 依赖，可直接做单元测试）。
 *
 * 与 [AppleLyricsCjkHighlightEngine] 共用完全一致的 [CjkLyricsHighlightPolicy] 分词与软断句规则，
 * 计算 `kka.Z` 刚建好的 `lyrics_pronunciation_vertical_group` 列表里，哪些相邻垂直组属于同一个
 * CJK 词、应当合并进同一个垂直容器（上排水平拼字、下排水平拼发音），从而消除词内因发音更宽导致的
 * 断裂空隙，同时完整保留每个原 `LyricsWord` 的独立逐字时间轴与扫光动画。
 */
internal object AppleLyricsPronunciationGroupAligner {

    data class PronunciationGroupItem(
        val childIndex: Int,
        val isMergeableVerticalGroup: Boolean,
        val rawText: String,
        val beginMs: Float,
        val endMs: Float,
        val separatedBefore: Boolean = false,
        val separatedAfter: Boolean = false,
    )

    /**
     * 计算应合并的相邻 `flexbox` 直接子索引闭区间列表（仅返回包含 `>= 2` 个子项的区间，按索引升序且互不重叠）。
     */
    fun planPronunciationGroupMerges(
        items: List<PronunciationGroupItem>,
        segmenter: (String, Int, BooleanArray?) -> List<IntRange> = CjkLyricsHighlightPolicy::segmentCjkRanges,
    ): List<IntRange> {
        if (items.size < 2) return emptyList()

        val cleanedTexts = Array(items.size) { i ->
            AppleLyricsCjkHighlightEngine.cleanHtmlText(items[i].rawText)
        }
        val coreTexts = Array(items.size) { i ->
            AppleLyricsCjkHighlightEngine.extractCoreChars(cleanedTexts[i])
        }
        val combinedCore = buildString(items.size * 2) {
            for (core in coreTexts) append(core)
        }
        if (combinedCore.isEmpty()) return emptyList()
        val language = CjkLyricsHighlightPolicy.detectLineCjkLanguage(combinedCore) ?: return emptyList()
        val maxSegLen = CjkLyricsHighlightPolicy.maxWordLength(language)

        fun isEligibleItem(idx: Int): Boolean {
            val item = items[idx]
            if (!item.isMergeableVerticalGroup) return false
            val core = coreTexts[idx]
            if (core.isEmpty() || item.endMs <= item.beginMs) return false
            return CjkLyricsHighlightPolicy.isAllCjkTarget(core, 0, core.length, language) &&
                !CjkLyricsHighlightPolicy.isL0Text(core)
        }

        val merges = ArrayList<IntRange>()
        var pos = 0
        while (pos < items.size) {
            if (!isEligibleItem(pos)) {
                pos++
                continue
            }
            var runEnd = pos
            while (runEnd + 1 < items.size) {
                val prev = items[runEnd]
                val next = items[runEnd + 1]
                if (!isEligibleItem(runEnd + 1)) break
                if (prev.separatedAfter || next.separatedBefore) break
                val prevClean = cleanedTexts[runEnd]
                if (prevClean.isNotEmpty() &&
                    (prevClean.last().isWhitespace() ||
                        CjkLyricsHighlightPolicy.isPunctuationCodePoint(prevClean.last().code))
                ) {
                    break
                }
                val nextClean = cleanedTexts[runEnd + 1]
                if (nextClean.isNotEmpty() &&
                    (nextClean.first().isWhitespace() ||
                        CjkLyricsHighlightPolicy.isPunctuationCodePoint(nextClean.first().code))
                ) {
                    break
                }
                val gap = next.beginMs - prev.endMs
                if (gap > CjkLyricsHighlightPolicy.CJK_WORD_GAP_MS) break
                runEnd++
            }

            val runCount = runEnd - pos + 1
            if (runCount >= 2) {
                val runTextBuilder = StringBuilder()
                val itemEndOffsets = IntArray(runCount)
                for (ri in 0 until runCount) {
                    runTextBuilder.append(coreTexts[pos + ri])
                    itemEndOffsets[ri] = runTextBuilder.length
                }
                val runText = runTextBuilder.toString()
                val softBreakAfter = if (runText.isNotEmpty()) {
                    var anyBreak = false
                    val flags = BooleanArray(runText.length)
                    for (ri in 0 until runCount - 1) {
                        val cur = items[pos + ri]
                        val nxt = items[pos + ri + 1]
                        if (CjkLyricsHighlightPolicy.shouldSoftBreak(
                                prevBeginMs = cur.beginMs,
                                prevEndMs = cur.endMs,
                                nextBeginMs = nxt.beginMs,
                                nextEndMs = nxt.endMs,
                            )
                        ) {
                            val bPos = itemEndOffsets[ri] - 1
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
                var rCursor = 0
                for (range in rawRanges) {
                    val startRi = rCursor
                    while (rCursor < runCount && itemEndOffsets[rCursor] <= range.last + 1) {
                        rCursor++
                    }
                    if (rCursor == startRi && rCursor < runCount && range.last + 1 < itemEndOffsets[rCursor]) {
                        continue
                    }
                    if (rCursor - startRi >= 2) {
                        val sliceIndices = (startRi until rCursor).map { pos + it }
                        val totalChars = sliceIndices.sumOf { coreTexts[it].length }
                        if (totalChars <= maxSegLen) {
                            val firstChild = items[sliceIndices.first()].childIndex
                            val lastChild = items[sliceIndices.last()].childIndex
                            if (lastChild > firstChild) {
                                merges.add(firstChild..lastChild)
                            }
                        } else if (language != CjkLyricsHighlightPolicy.LANGUAGE_CHINESE) {
                            var cur = 0
                            while (cur < sliceIndices.size) {
                                var end = cur
                                var accChars = 0
                                while (end < sliceIndices.size &&
                                    (end == cur || accChars + coreTexts[sliceIndices[end]].length <= maxSegLen)
                                ) {
                                    accChars += coreTexts[sliceIndices[end]].length
                                    end++
                                }
                                if (end - cur >= 2) {
                                    val firstChild = items[sliceIndices[cur]].childIndex
                                    val lastChild = items[sliceIndices[end - 1]].childIndex
                                    if (lastChild > firstChild) {
                                        merges.add(firstChild..lastChild)
                                    }
                                }
                                cur = end
                            }
                        }
                    }
                }
            }

            pos = runEnd + 1
        }

        return merges
    }
}

/**
 * Apple Music 发音歌词与 CJK 分词统一对齐 Hook 协调器（归属「补全 CJK 歌词高光」开关）。
 *
 * 两层协同：
 * 1. `LYRICS_TTML_PARSER` 参数改写 Hook：解析前按 CJK 分词拆分被 Apple 错合的多字词块与对应发音；
 * 2. `LYRICS_WORD_RENDER_ADAPTER`（`kka.Z`）后置 Hook：在 `flexbox.measure()` 与 `w()` 建遮罩前，
 *    将属于同一 CJK 词的相邻 `lyrics_pronunciation_vertical_group` 合并进同一个垂直容器并重算 `eVar.n`
 *    子索引，保持原生逐字时间轴、折行与双层扫光遮罩完全一致。
 */
internal class AppleLyricsPronunciationAlignHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val isEnabled: () -> Boolean,
    private val ensureSegmenterWarmedUpAsync: () -> Unit,
) {
    private val ttmlAlignHitLogged = AtomicBoolean(false)
    private val groupMergeHitLogged = AtomicBoolean(false)

    private val lyricsNativeTarget by lazy {
        runtime.hookResolver.resolveClass(AppleMusicHookPoint.LYRICS_VIEW_MODEL_LOAD).target
    }

    private class FieldBox(val field: Field?)

    private class CachedVectorGetMethod(
        val method: Method,
        val takesLongIndex: Boolean,
    )

    private class PairAccessor(
        val firstField: Field,
        val secondField: Field,
        val constructor: Constructor<*>,
        val firstIsArg0: Boolean,
    ) {
        fun readFirstInt(pair: Any): Int? = runCatching {
            (firstField.get(pair) as? Number)?.toInt()
        }.getOrNull()

        fun withFirst(oldPair: Any, newFirst: Int): Any? = runCatching {
            val oldSecond = secondField.get(oldPair)
            if (firstIsArg0) {
                constructor.newInstance(newFirst, oldSecond)
            } else {
                constructor.newInstance(oldSecond, newFirst)
            }
        }.getOrNull()
    }

    private val wordPropsMapFieldCache = ConcurrentHashMap<Class<*>, FieldBox>()
    private val wordPropsTextFieldCache = ConcurrentHashMap<Class<*>, FieldBox>()
    private val bindingRootViewFieldCache = ConcurrentHashMap<Class<*>, FieldBox>()
    private val pairAccessorCache = ConcurrentHashMap<Class<*>, PairAccessor>()
    private val unsupportedPairClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val vectorGetMethodCache = ConcurrentHashMap<Class<*>, CachedVectorGetMethod>()
    private val missingVectorGetClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val zeroArgMethodCache = ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, Method>>()

    private fun resolveZeroArgMethod(clazz: Class<*>, name: String): Method? {
        val map = zeroArgMethodCache.computeIfAbsent(clazz) { ConcurrentHashMap() }
        map[name]?.let { return it }
        var cur: Class<*>? = clazz
        while (cur != null) {
            for (m in cur.declaredMethods) {
                if (m.name == name && !Modifier.isStatic(m.modifiers) && m.parameterCount == 0) {
                    m.isAccessible = true
                    map[name] = m
                    return m
                }
            }
            cur = cur.superclass
        }
        return null
    }

    private var cachedVerticalGroupResId: Int = UNRESOLVED_RES_ID

    fun installHooks(
        installed: MutableList<String>,
        failed: MutableList<String>,
    ) {
        // 1) TTML 解析前重写 Hook（仅拆分跨 CJK 词边界且发音可确定性对齐的错合多字块）。
        runCatching {
            val resolved = runtime.hookResolver.resolveMethod(AppleMusicHookPoint.LYRICS_TTML_PARSER)
            runtime.hookRegistrar.installArgumentRewriteHook(resolved.method) { chain ->
                if (!isEnabled()) return@installArgumentRewriteHook null
                val rawTtml = chain.args.firstOrNull() as? String ?: return@installArgumentRewriteHook null
                if (rawTtml.isEmpty()) return@installArgumentRewriteHook null
                if (Looper.myLooper() != Looper.getMainLooper()) {
                    // 后台解析线程可直接同步确保离线词典已加载，保证冷启动首首歌也能精确分词。
                    runCatching {
                        CjkLyricsHighlightPolicy.warmUpOfflineSegmenter(
                            runtime.application,
                            runtime.host.moduleApkPath,
                        )
                    }
                } else {
                    ensureSegmenterWarmedUpAsync()
                }
                val rewritten = runCatching {
                    AppleLyricsTtmlPronunciationAligner.rewrite(rawTtml)
                }.getOrNull() ?: return@installArgumentRewriteHook null
                if (rewritten === rawTtml) return@installArgumentRewriteHook null
                if (AppleProviderEnvironment.diagnosticsEnabled &&
                    ttmlAlignHitLogged.compareAndSet(false, true)
                ) {
                    ProviderLogger.diagnostic(
                        "Apple Music CJK 发音 TTML 对齐首次命中: beforeBytes=${rawTtml.length}, afterBytes=${rewritten.length}",
                    )
                }
                chain.args.toTypedArray().also { it[0] = rewritten }
            }
            installed += "CjkPronAlign.TTMLParser#${resolved.method.name}"
        }.onFailure { throwable ->
            failed += "CjkPronAlign.TTMLParser:${throwable.javaClass.simpleName}"
        }

        // 2) kka.Z 后置 Hook：按 CJK 分词将同词相邻 lyrics_pronunciation_vertical_group 合并。
        val wordVectorClassName = runCatching {
            runtime.hookResolver.resolveClass(AppleMusicHookPoint.LYRICS_WORD_VECTOR_CLASS).target.className
        }.getOrNull() ?: return

        val adapterClasses = runCatching {
            runtime.hookResolver.resolveClasses(AppleMusicHookPoint.LYRICS_WORD_RENDER_ADAPTER)
        }.getOrDefault(emptyList())

        for (resolvedAdapter in adapterClasses) {
            val adapterClass = resolvedAdapter.clazz
            val renderMethod = generateSequence(adapterClass) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull { method ->
                    method.parameterTypes.size >= 7 &&
                        method.parameterTypes[0].name == wordVectorClassName &&
                        method.parameterTypes[1] == android.util.ArrayMap::class.java &&
                        method.returnType == android.util.ArrayMap::class.java
                }
            if (renderMethod == null) {
                failed += "CjkPronAlign.${adapterClass.simpleName}.wordBuilderNotFound"
                continue
            }
            runCatching {
                renderMethod.isAccessible = true
                runtime.hookRegistrar.installHook(
                    executable = renderMethod,
                    after = { chain, result ->
                        onWordLineBuiltAfter(chain.args, result)
                    },
                )
                installed += "CjkPronAlign.${adapterClass.simpleName}#${renderMethod.name}[group-merge]"
            }.onFailure { throwable ->
                failed += "CjkPronAlign.${adapterClass.simpleName}:${throwable.javaClass.simpleName}"
            }
        }
    }

    private fun onWordLineBuiltAfter(args: List<Any?>, result: Any?) {
        if (!isEnabled()) return
        val wordVector = args.getOrNull(0) ?: return
        val pronMap = args.getOrNull(1) as? Map<*, *> ?: return
        if (pronMap.isEmpty()) return
        val flexbox = args.getOrNull(2) as? ViewGroup ?: return
        val mainMap = result as? Map<*, *> ?: return
        if (mainMap.isEmpty() || flexbox.childCount < 2) return

        // 仅在主词与发音均为 LTR 时合并，跳过混合 RTL/LTR（r0 独立重排路径）。
        val isMainRtl = args.getOrNull(5) as? Boolean ?: false
        val isPronRtl = args.getOrNull(6) as? Boolean ?: false
        if (isMainRtl || isPronRtl) return

        val childCount = flexbox.childCount
        val wordIdsByChild = Array<ArrayList<Int>?>(childCount) { null }
        val wordTextById = HashMap<Int, String>(mainMap.size * 2)
        for ((keyObj, eVar) in mainMap) {
            val wordId = (keyObj as? Number)?.toInt() ?: continue
            if (eVar == null) continue
            readWordPropsText(eVar)?.let { wordTextById[wordId] = it }
            val bindingMap = readWordPropsBindingMap(eVar) ?: continue
            for (pairObj in bindingMap.values) {
                if (pairObj == null) continue
                val childIdx = resolvePairAccessor(pairObj.javaClass)?.readFirstInt(pairObj) ?: continue
                if (childIdx in 0 until childCount) {
                    val list = wordIdsByChild[childIdx] ?: ArrayList<Int>(2).also { wordIdsByChild[childIdx] = it }
                    if (wordId !in list) list.add(wordId)
                }
            }
        }

        val rawWordsById = readRawWordMetaById(wordVector, wordTextById)
        if (rawWordsById.size < 2) return

        val verticalGroupResId = resolveVerticalGroupResId(flexbox)
        val items = ArrayList<AppleLyricsPronunciationGroupAligner.PronunciationGroupItem>(childCount)
        for (childIdx in 0 until childCount) {
            val child = flexbox.getChildAt(childIdx)
            val wordIds = wordIdsByChild[childIdx]
            val mergeable = child != null &&
                !wordIds.isNullOrEmpty() &&
                isMergeablePronunciationVerticalGroup(child, verticalGroupResId)
            if (!mergeable || wordIds == null) {
                items.add(
                    AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(
                        childIndex = childIdx,
                        isMergeableVerticalGroup = false,
                        rawText = "",
                        beginMs = 0f,
                        endMs = 0f,
                        separatedBefore = true,
                        separatedAfter = true,
                    ),
                )
                continue
            }

            val metas = ArrayList<RawWordMeta>(wordIds.size)
            for (wid in wordIds) {
                rawWordsById[wid]?.let { metas.add(it) }
            }
            if (metas.size != wordIds.size) {
                items.add(
                    AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(
                        childIndex = childIdx,
                        isMergeableVerticalGroup = false,
                        rawText = "",
                        beginMs = 0f,
                        endMs = 0f,
                        separatedBefore = true,
                        separatedAfter = true,
                    ),
                )
                continue
            }
            metas.sortBy { it.orderIndex }
            val text = if (metas.size == 1) metas[0].rawText else metas.joinToString("") { it.rawText }
            items.add(
                AppleLyricsPronunciationGroupAligner.PronunciationGroupItem(
                    childIndex = childIdx,
                    isMergeableVerticalGroup = true,
                    rawText = text,
                    beginMs = metas.first().beginMs,
                    endMs = metas.last().endMs,
                    separatedBefore = metas.first().separatedBefore,
                    separatedAfter = metas.last().separatedAfter,
                ),
            )
        }

        val mergeRanges = AppleLyricsPronunciationGroupAligner.planPronunciationGroupMerges(items)
        if (mergeRanges.isEmpty()) return

        // 执行垂直组视图合并并记录待移除的冗余空容器（从后往前移除以维持遍历期间索引稳定）。
        val toRemove = ArrayList<View>(mergeRanges.sumOf { it.last - it.first })
        var mergedCount = 0
        for (range in mergeRanges) {
            val group0 = flexbox.getChildAt(range.first) as? LinearLayout ?: continue
            val extraGroups = ArrayList<LinearLayout>(range.last - range.first)
            var allValid = true
            for (ci in (range.first + 1)..range.last) {
                val g = flexbox.getChildAt(ci) as? LinearLayout
                if (g == null || !isMergeablePronunciationVerticalGroup(g, verticalGroupResId)) {
                    allValid = false
                    break
                }
                extraGroups.add(g)
            }
            if (!allValid || extraGroups.isEmpty()) continue
            if (mergeVerticalGroupsIntoFirst(group0, extraGroups)) {
                toRemove.addAll(extraGroups)
                mergedCount++
            }
        }
        if (mergedCount == 0 || toRemove.isEmpty()) return

        for (v in toRemove) {
            flexbox.removeView(v)
        }

        // 重算 mainMap 与 pronMap 中所有 ViewDataBinding 的 flexbox 直接子索引（eVar.n）。
        reindexWordMapFlexChildIndices(mainMap, flexbox)
        reindexWordMapFlexChildIndices(pronMap, flexbox)

        if (AppleProviderEnvironment.diagnosticsEnabled &&
            groupMergeHitLogged.compareAndSet(false, true)
        ) {
            val preview = mergeRanges.take(3).joinToString(",") { r ->
                (r.first..r.last).joinToString("+") { idx ->
                    AppleLyricsCjkHighlightEngine.extractCoreChars(
                        AppleLyricsCjkHighlightEngine.cleanHtmlText(items[idx].rawText),
                    )
                }
            }
            ProviderLogger.diagnostic(
                "Apple Music CJK 发音分组对齐首次命中: mergedGroups=$mergedCount, " +
                    "children=$childCount->${flexbox.childCount}, sample=[$preview]",
            )
        }
    }

    private fun toLinearChildParams(
        existing: ViewGroup.LayoutParams?,
        defaultHeight: Int,
    ): LinearLayout.LayoutParams {
        val h = existing?.height ?: defaultHeight
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, h)
        if (existing is ViewGroup.MarginLayoutParams) {
            lp.setMargins(existing.leftMargin, existing.topMargin, existing.rightMargin, existing.bottomMargin)
            lp.marginStart = existing.marginStart
            lp.marginEnd = existing.marginEnd
        }
        if (existing is LinearLayout.LayoutParams) {
            lp.gravity = existing.gravity
        }
        return lp
    }

    private fun mergeVerticalGroupsIntoFirst(
        group0: LinearLayout,
        others: List<LinearLayout>,
    ): Boolean {
        if (group0.childCount != 2) return false
        val context = group0.context

        // 1) 顶排（主歌词）：确保 group0 child 0 为水平 LinearLayout，然后依次并入其余组的顶排字视图。
        val existingTop0 = group0.getChildAt(0)
        val topRow: LinearLayout = if (existingTop0 is LinearLayout && existingTop0.orientation == LinearLayout.HORIZONTAL) {
            existingTop0
        } else {
            val top0Params = existingTop0.layoutParams
            group0.removeViewAt(0)
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                clipChildren = false
                clipToPadding = false
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                addView(
                    existingTop0,
                    toLinearChildParams(top0Params, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }.also { created ->
                group0.addView(
                    created,
                    0,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }

        // 2) 底排（发音歌词）：把各组 child 1（发音 CustomTextView）并入同一水平 LinearLayout。
        val existingBottom0 = group0.getChildAt(1)
        val bottomRow: LinearLayout = if (existingBottom0 is LinearLayout && existingBottom0.orientation == LinearLayout.HORIZONTAL) {
            existingBottom0
        } else {
            val bottom0Params = existingBottom0.layoutParams
            group0.removeViewAt(1)
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                clipChildren = false
                clipToPadding = false
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                addView(
                    existingBottom0,
                    toLinearChildParams(bottom0Params, ViewGroup.LayoutParams.MATCH_PARENT),
                )
            }.also { created ->
                group0.addView(
                    created,
                    1,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        }

        for (other in others) {
            if (other.childCount != 2) continue
            val otherTop = other.getChildAt(0)
            val otherBottom = other.getChildAt(1)
            other.removeAllViews()

            if (otherTop is ViewGroup) {
                val movedChildren = ArrayList<View>(otherTop.childCount)
                for (i in 0 until otherTop.childCount) {
                    otherTop.getChildAt(i)?.let { movedChildren.add(it) }
                }
                otherTop.removeAllViews()
                for (c in movedChildren) {
                    topRow.addView(
                        c,
                        toLinearChildParams(c.layoutParams, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                }
            } else if (otherTop != null) {
                topRow.addView(
                    otherTop,
                    toLinearChildParams(otherTop.layoutParams, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }

            if (otherBottom is ViewGroup) {
                val movedPron = ArrayList<View>(otherBottom.childCount)
                for (i in 0 until otherBottom.childCount) {
                    otherBottom.getChildAt(i)?.let { movedPron.add(it) }
                }
                otherBottom.removeAllViews()
                for (p in movedPron) {
                    bottomRow.addView(
                        p,
                        toLinearChildParams(p.layoutParams, ViewGroup.LayoutParams.MATCH_PARENT),
                    )
                }
            } else if (otherBottom != null) {
                bottomRow.addView(
                    otherBottom,
                    toLinearChildParams(otherBottom.layoutParams, ViewGroup.LayoutParams.MATCH_PARENT),
                )
            }
        }
        return true
    }

    private fun reindexWordMapFlexChildIndices(wordMap: Map<*, *>, flexbox: ViewGroup) {
        for (eVar in wordMap.values) {
            if (eVar == null) continue
            @Suppress("UNCHECKED_CAST")
            val bindingMap = readWordPropsBindingMap(eVar) as? MutableMap<Any?, Any?> ?: continue
            if (bindingMap.isEmpty()) continue
            val updates = ArrayList<Pair<Any?, Any?>>(bindingMap.size)
            for ((bindingObj, pairObj) in bindingMap) {
                if (bindingObj == null || pairObj == null) continue
                val rootView = readBindingRootView(bindingObj) ?: continue
                val directChild = findDirectChildOf(rootView, flexbox) ?: continue
                val newIdx = flexbox.indexOfChild(directChild)
                if (newIdx < 0) continue
                val accessor = resolvePairAccessor(pairObj.javaClass) ?: continue
                val oldIdx = accessor.readFirstInt(pairObj)
                if (oldIdx != newIdx) {
                    val updatedPair = accessor.withFirst(pairObj, newIdx) ?: continue
                    updates.add(bindingObj to updatedPair)
                }
            }
            for ((k, v) in updates) {
                bindingMap[k] = v
            }
        }
    }

    private fun findDirectChildOf(descendant: View, ancestor: ViewGroup): View? {
        var cur: View = descendant
        var depth = 0
        while (depth < 16) {
            val parent = cur.parent
            if (parent === ancestor) return cur
            cur = parent as? View ?: return null
            depth++
        }
        return null
    }

    private fun isMergeablePronunciationVerticalGroup(view: View, verticalGroupResId: Int): Boolean {
        if (view !is LinearLayout || view.orientation != LinearLayout.VERTICAL || view.childCount != 2) {
            return false
        }
        val idMatched = (verticalGroupResId != 0 && view.id == verticalGroupResId) ||
            view.tag == VERTICAL_GROUP_DATABINDING_TAG
        if (!idMatched) return false
        val top = view.getChildAt(0) ?: return false
        val bottom = view.getChildAt(1) ?: return false
        val topOk = top is TextView || (top is LinearLayout && top.orientation == LinearLayout.HORIZONTAL && top.childCount > 0)
        val bottomOk = bottom is TextView || (bottom is LinearLayout && bottom.orientation == LinearLayout.HORIZONTAL && bottom.childCount > 0)
        return topOk && bottomOk
    }

    private fun resolveVerticalGroupResId(view: View): Int {
        if (cachedVerticalGroupResId != UNRESOLVED_RES_ID) return cachedVerticalGroupResId
        cachedVerticalGroupResId = runCatching {
            view.resources.getIdentifier(
                VERTICAL_GROUP_RES_NAME,
                "id",
                AppleLyricsBlurHooks.APPLE_MUSIC_PACKAGE,
            )
        }.getOrDefault(0)
        return cachedVerticalGroupResId
    }

    private data class RawWordMeta(
        val orderIndex: Int,
        val wordId: Int,
        val rawText: String,
        val beginMs: Float,
        val endMs: Float,
        val separatedBefore: Boolean,
        val separatedAfter: Boolean,
    )

    /**
     * 按 Apple Music `kka.Z` 同款空白吸收规则遍历原生 `LyricsWordVector`，提取每个 `wordId`
     * 的文本（优先直接复用 `mainMap` 中 `PlayerLyricsViewModel$e` 已构建好的纯 Java `String` 字段，
     * 避免对全行词重复触发 `LyricsWordNative.getHtmlLineText()` native JNI）与起止时间。
     */
    private fun readRawWordMetaById(
        wordVector: Any,
        wordTextById: Map<Int, String> = emptyMap(),
    ): Map<Int, RawWordMeta> {
        val sizeMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_SIZE_METHOD)
        val getMethodName = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
        val ptrGetMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
        val textMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
        val beginMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD)
        val endMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_END_METHOD)
        val wordIdMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_WORD_ID_METHOD)
        val wsMethod = lyricsNativeTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_NATIVE_WHITESPACE_METHOD)

        val size = try {
            (resolveZeroArgMethod(wordVector.javaClass, sizeMethod)?.invoke(wordVector) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        } ?: return emptyMap()
        if (size <= 0 || size > 512) return emptyMap()
        val cachedGet = resolveVectorGetMethod(wordVector.javaClass, getMethodName) ?: return emptyMap()

        data class RawEntry(
            val wordId: Int,
            val text: String,
            val beginMs: Float,
            val endMs: Float,
            val isWhitespace: Boolean,
        )

        val entries = ArrayList<RawEntry>(size)
        var cachedPtrGet: Method? = null
        var cachedText: Method? = null
        var cachedBegin: Method? = null
        var cachedEnd: Method? = null
        var cachedWordId: Method? = null
        var cachedWs: Method? = null
        AppleLyricTextTransform.withRawReads {
            for (i in 0 until size) {
                val ptr = try {
                    val arg: Any = if (cachedGet.takesLongIndex) i.toLong() else i
                    cachedGet.method.invoke(wordVector, arg)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val nativeWord = try {
                    val pm = cachedPtrGet ?: resolveZeroArgMethod(ptr.javaClass, ptrGetMethod).also { cachedPtrGet = it }
                    if (pm != null) pm.invoke(ptr) else ptr
                } catch (_: Throwable) {
                    ptr
                } ?: ptr
                val wordClass = nativeWord.javaClass
                val isWs = try {
                    val wm = cachedWs ?: resolveZeroArgMethod(wordClass, wsMethod).also { cachedWs = it }
                    wm?.invoke(nativeWord) as? Boolean
                } catch (_: Throwable) {
                    null
                } == true
                if (isWs) {
                    entries.add(RawEntry(-1, " ", 0f, 0f, isWhitespace = true))
                    continue
                }
                val wordId = try {
                    val idm = cachedWordId ?: resolveZeroArgMethod(wordClass, wordIdMethod).also { cachedWordId = it }
                    (idm?.invoke(nativeWord) as? Number)?.toInt()
                } catch (_: Throwable) {
                    null
                } ?: -1
                val text = wordTextById[wordId] ?: run {
                    val cached = AppleNativeLyricTextCache.getRawOrMiss(
                        nativeWord,
                        AppleNativeLyricTextCache.SLOT_WORD_HTML,
                    )
                    if (cached !== AppleNativeLyricTextCache.MISS) {
                        (cached as? String).orEmpty()
                    } else {
                        try {
                            val tm = cachedText ?: resolveZeroArgMethod(wordClass, textMethod).also { cachedText = it }
                            tm?.invoke(nativeWord) as? String
                        } catch (_: Throwable) {
                            null
                        }.orEmpty()
                    }
                }
                val begin = try {
                    val bm = cachedBegin ?: resolveZeroArgMethod(wordClass, beginMethod).also { cachedBegin = it }
                    (bm?.invoke(nativeWord) as? Number)?.toFloat()
                } catch (_: Throwable) {
                    null
                } ?: 0f
                val end = try {
                    val em = cachedEnd ?: resolveZeroArgMethod(wordClass, endMethod).also { cachedEnd = it }
                    (em?.invoke(nativeWord) as? Number)?.toFloat()
                } catch (_: Throwable) {
                    null
                } ?: begin
                entries.add(RawEntry(wordId, text, begin, end, isWhitespace = false))
            }
        }
        if (entries.isEmpty()) return emptyMap()

        val result = LinkedHashMap<Int, RawWordMeta>(entries.size)
        var order = 0
        var i = 0
        var pendingSepBefore = false
        while (i < entries.size) {
            val e = entries[i]
            if (e.isWhitespace) {
                pendingSepBefore = true
                i++
                continue
            }
            var sepAfter = false
            var j = i + 1
            while (j < entries.size && entries[j].isWhitespace) {
                sepAfter = true
                j++
            }
            if (e.wordId >= 0) {
                result[e.wordId] = RawWordMeta(
                    orderIndex = order++,
                    wordId = e.wordId,
                    rawText = e.text,
                    beginMs = e.beginMs,
                    endMs = e.endMs,
                    separatedBefore = pendingSepBefore,
                    separatedAfter = sepAfter,
                )
            }
            pendingSepBefore = sepAfter
            i = j
        }
        return result
    }

    private fun resolveVectorGetMethod(clazz: Class<*>, methodName: String): CachedVectorGetMethod? {
        vectorGetMethodCache[clazz]?.let { return it }
        if (clazz in missingVectorGetClasses) return null
        val resolved = generateSequence(clazz) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.name == methodName &&
                    !Modifier.isStatic(method.modifiers) &&
                    method.parameterCount == 1 &&
                    (method.parameterTypes[0] == Long::class.javaPrimitiveType ||
                        method.parameterTypes[0] == Int::class.javaPrimitiveType)
            }
            ?.let { method ->
                method.isAccessible = true
                CachedVectorGetMethod(
                    method = method,
                    takesLongIndex = method.parameterTypes[0] == Long::class.javaPrimitiveType,
                )
            }
        if (resolved != null) {
            vectorGetMethodCache[clazz] = resolved
            return resolved
        }
        missingVectorGetClasses.add(clazz)
        return null
    }

    private fun readWordPropsBindingMap(wordProps: Any): Map<*, *>? {
        val clazz = wordProps.javaClass
        val field = wordPropsMapFieldCache.getOrPut(clazz) {
            FieldBox(
                clazz.declaredFields.firstOrNull { f ->
                    !Modifier.isStatic(f.modifiers) && Map::class.java.isAssignableFrom(f.type)
                }?.apply { isAccessible = true },
            )
        }.field ?: return null
        return runCatching { field.get(wordProps) as? Map<*, *> }.getOrNull()
    }

    private fun readWordPropsText(wordProps: Any): String? {
        val clazz = wordProps.javaClass
        val field = wordPropsTextFieldCache.getOrPut(clazz) {
            FieldBox(
                clazz.declaredFields.firstOrNull { f ->
                    !Modifier.isStatic(f.modifiers) && f.type == String::class.java
                }?.apply { isAccessible = true },
            )
        }.field ?: return null
        return runCatching { field.get(wordProps) as? String }.getOrNull()
    }

    private fun readBindingRootView(binding: Any): View? {
        val clazz = binding.javaClass
        val field = bindingRootViewFieldCache.getOrPut(clazz) {
            FieldBox(
                generateSequence<Class<*>>(clazz) { it.superclass }
                    .firstOrNull { it.name == VIEW_DATA_BINDING_CLASS_NAME }
                    ?.declaredFields
                    ?.firstOrNull { f -> !Modifier.isStatic(f.modifiers) && f.type == View::class.java }
                    ?.apply { isAccessible = true },
            )
        }.field ?: return null
        return runCatching { field.get(binding) as? View }.getOrNull()
    }

    private fun resolvePairAccessor(clazz: Class<*>): PairAccessor? {
        pairAccessorCache[clazz]?.let { return it }
        if (clazz in unsupportedPairClasses) return null
        val instanceFields = clazz.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        if (instanceFields.size != 2) {
            unsupportedPairClasses.add(clazz)
            return null
        }
        val finalField = instanceFields.firstOrNull { Modifier.isFinal(it.modifiers) }
        val mutableField = instanceFields.firstOrNull { !Modifier.isFinal(it.modifiers) }
        if (finalField == null || mutableField == null) {
            unsupportedPairClasses.add(clazz)
            return null
        }
        finalField.isAccessible = true
        mutableField.isAccessible = true
        val ctor = clazz.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.size == 2 &&
                c.parameterTypes.all { p -> p == Any::class.java || p == Serializable::class.java }
        }?.apply { isAccessible = true }
        if (ctor == null) {
            unsupportedPairClasses.add(clazz)
            return null
        }
        // 构造一次探测实例，确定 2 参构造函数哪个参数写入 finalField（flexChildIndex）。
        val probe = runCatching { ctor.newInstance(101, 202) }.getOrNull()
        val probeFirst = probe?.let { runCatching { finalField.get(it) }.getOrNull() }
        val firstIsArg0 = when (probeFirst) {
            101 -> true
            202 -> false
            else -> {
                unsupportedPairClasses.add(clazz)
                return null
            }
        }
        return PairAccessor(
            firstField = finalField,
            secondField = mutableField,
            constructor = ctor,
            firstIsArg0 = firstIsArg0,
        ).also { pairAccessorCache[clazz] = it }
    }

    private companion object {
        const val UNRESOLVED_RES_ID = -1
        const val VERTICAL_GROUP_RES_NAME = "lyrics_pronunciation_vertical_group"
        const val VERTICAL_GROUP_DATABINDING_TAG = "layout/lyrics_pronunciation_vertical_group_0"
        const val VIEW_DATA_BINDING_CLASS_NAME = "androidx.databinding.ViewDataBinding"
    }
}
