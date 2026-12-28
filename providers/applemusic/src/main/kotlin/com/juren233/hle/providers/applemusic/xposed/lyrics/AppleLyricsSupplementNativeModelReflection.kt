/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import com.juren233.hyperlyricsenhanced.common.lyric.AppleSystemFontWeightPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.RomanizationPolicy
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal data class NativePronunciationVectorSummary(
    val rawText: String?,
    val renderableBegins: List<Int>,
)

/**
 * 原生 JavaCPP 歌词文本缓存：
 *
 * PID 4762 实机证实被 LSPosed Hook 的 native 方法（`LyricsWordNative.getHtmlLineText` /
 * `LyricsLineNative.getHtml*Text`）单次 `proceed` 耗时 `0.6–1.5ms`，而纯 Java 读取
 * `org.bytedeco.javacpp.Pointer.address` 仅需数纳秒。按 `(slot, pointerAddress)` 缓存
 * 原始返回值并在歌曲切换或音/译切换时递增 generation 清空，可让 `hookAppleLyricTextGetter`
 * 与各内部扫描共享同一份结果、消除每行上百次重复 native 调用。
 * 非 `Pointer` 实例（例如单元测试桩）返回 `0L`，绝不误命中缓存。
 */
internal object AppleNativeLyricTextCache {
    const val SLOT_WORD_HTML = 0
    const val SLOT_LINE_HTML = 1
    const val SLOT_LINE_BG_HTML = 2
    const val SLOT_LINE_PRON_HTML = 3
    const val SLOT_LINE_PRON_BG_HTML = 4
    private const val MAX_ENTRIES = 4096
    private const val ADDRESS_MASK = 0x00FF_FFFF_FFFF_FFFFL
    private const val POINTER_CLASS_NAME = "org.bytedeco.javacpp.Pointer"
    private const val NULL_SENTINEL = "\u0000__HLE_NULL__"

    private class FieldBox(val field: Field?)

    private val addressFields = ConcurrentHashMap<Class<*>, FieldBox>()
    private val cache = ConcurrentHashMap<Long, String>()
    private val generationCounter = AtomicInteger(1)

    @Volatile
    private var lastSongAddress: Long = 0L

    @Volatile
    private var lastSongId: String? = null

    val generation: Int
        get() = generationCounter.get()

    fun pointerAddress(obj: Any?): Long {
        if (obj == null) return 0L
        val field = addressFields.getOrPut(obj.javaClass) {
            var resolved: Field? = null
            var cur: Class<*>? = obj.javaClass
            while (cur != null) {
                if (cur.name == POINTER_CLASS_NAME) {
                    resolved = runCatching {
                        cur.getDeclaredField("address").apply { isAccessible = true }
                    }.getOrNull()
                    break
                }
                cur = cur.superclass
            }
            FieldBox(resolved)
        }.field ?: return 0L
        return try {
            field.getLong(obj)
        } catch (_: Throwable) {
            0L
        }
    }

    fun noteSongNative(songNative: Any?, songId: String?) {
        val addr = pointerAddress(songNative)
        val songChanged = (songId != null && songId != lastSongId) ||
            (addr != 0L && addr != lastSongAddress)
        if (songChanged) {
            lastSongId = songId
            lastSongAddress = addr
            invalidate()
        }
    }

    fun invalidate() {
        generationCounter.incrementAndGet()
        cache.clear()
    }

    fun packKey(address: Long, slot: Int): Long =
        (slot.toLong() shl 56) or (address and ADDRESS_MASK)

    fun getRawOrMiss(obj: Any?, slot: Int): Any? {
        val addr = pointerAddress(obj)
        if (addr == 0L) return MISS
        val stored = cache[packKey(addr, slot)] ?: return MISS
        return if (stored === NULL_SENTINEL) null else stored
    }

    fun putRaw(obj: Any?, slot: Int, value: String?) {
        val addr = pointerAddress(obj)
        if (addr == 0L) return
        if (cache.size >= MAX_ENTRIES) {
            cache.clear()
        }
        cache[packKey(addr, slot)] = value ?: NULL_SENTINEL
    }

    val MISS: Any = Any()
}

internal object NativeLyricsWordReflectionCache {
    class IndexedGetMethod(
        val method: Method,
        val takesLong: Boolean,
    )

    private val sizeMethods = ConcurrentHashMap<Class<*>, Method>()
    private val indexedGetMethods = ConcurrentHashMap<Class<*>, IndexedGetMethod>()
    private val missingIndexedGetClasses = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())
    private val zeroArgMethods = ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, Method>>()

    fun sizeMethod(clazz: Class<*>, name: String): Method? =
        zeroArgMethod(clazz, name)

    fun indexedGetMethod(clazz: Class<*>, name: String): IndexedGetMethod? {
        indexedGetMethods[clazz]?.let { return it }
        if (clazz in missingIndexedGetClasses) return null
        var intMatch: Method? = null
        var longMatch: Method? = null
        var cur: Class<*>? = clazz
        while (cur != null) {
            for (m in cur.declaredMethods) {
                if (m.name != name || Modifier.isStatic(m.modifiers) || m.parameterCount != 1) continue
                when (m.parameterTypes[0]) {
                    Int::class.javaPrimitiveType -> if (intMatch == null) intMatch = m
                    Long::class.javaPrimitiveType -> if (longMatch == null) longMatch = m
                }
            }
            cur = cur.superclass
        }
        val resolved = when {
            intMatch != null -> IndexedGetMethod(intMatch.apply { isAccessible = true }, takesLong = false)
            longMatch != null -> IndexedGetMethod(longMatch.apply { isAccessible = true }, takesLong = true)
            else -> null
        }
        if (resolved != null) {
            indexedGetMethods[clazz] = resolved
            return resolved
        }
        missingIndexedGetClasses.add(clazz)
        return null
    }

    fun zeroArgMethod(clazz: Class<*>, name: String): Method? {
        val map = zeroArgMethods.computeIfAbsent(clazz) { ConcurrentHashMap() }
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
}

/** Apple 原生歌词模型（SongInfo/LyricsSection/LyricsLine/LyricsWord）的只读反射访问。 */
internal fun AppleLyricsSupplementHooks.appleLyricsCurrentPlaybackPositionMs(): Long? =
    playbackHooks().currentPositionMs()

internal fun AppleLyricsSupplementHooks.isAppleLyricsRecyclerView(recyclerView: Any): Boolean =
    blurHooks.isAppleLyricsRecyclerView(recyclerView)

internal fun AppleLyricsSupplementHooks.resolveAppleLyricsRecyclerView(fragment: Any): Any? =
    blurHooks.resolveAppleLyricsRecyclerView(fragment)

internal fun AppleLyricsSupplementHooks.isAppleRecyclerViewInstance(value: Any): Boolean =
    blurHooks.isAppleRecyclerViewInstance(value)

internal fun AppleLyricsSupplementHooks.isAppleRecyclerViewClass(clazz: Class<*>): Boolean =
    blurHooks.isAppleRecyclerViewClass(clazz)

internal fun AppleLyricsSupplementHooks.appleRecyclerAdapter(recyclerView: Any): Any? =
    blurHooks.appleRecyclerAdapter(recyclerView)

internal fun AppleLyricsSupplementHooks.appleRecyclerAdapterItemCount(adapter: Any): Int =
    blurHooks.appleRecyclerAdapterItemCount(adapter)

internal fun AppleLyricsSupplementHooks.appleRecyclerNotifyDataSetChanged(adapter: Any) =
    blurHooks.appleRecyclerNotifyDataSetChanged(adapter)

internal fun AppleLyricsSupplementHooks.onlineTranslationForNativeLine(line: Any?): String? {
    if (line == null || !hasAnyOnlineTranslation(currentAppleLyricsSongId)) return null
    val begin = (
        lyricsNativeCall(line, AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD) as? Number
        )?.toLong()
        ?: return null
    val end = (
        lyricsNativeCall(line, AppleMusicRuntimeMember.LYRICS_NATIVE_END_METHOD) as? Number
        )?.toLong()
        ?: return null
    val text = AppleLyricTextTransform.withRawReads {
        lyricsNativeCall(line, AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
            as? String
    }
    val storeTranslation = if (presentsOnlineTranslation(currentAppleLyricsSongId)) {
        nativeOnlineTranslationStore.translation(
            songId = currentAppleLyricsSongId,
            begin = begin,
            end = end,
            text = text,
        )
    } else {
        null
    }
    return storeTranslation ?: missingLyricsSupplement().translationForLine(
        songId = currentAppleLyricsSongId,
        begin = begin,
        end = end,
        text = text,
    )
}

internal fun AppleLyricsSupplementHooks.hasAnyOnlineTranslation(songId: String?): Boolean =
    (presentsOnlineTranslation(songId) && nativeOnlineTranslationStore.hasTranslation(songId)) ||
        missingLyricsSupplement().hasTranslation(songId)
// 注意：这里刻意不计入 hasTtmlCatalogSource。LB 来源的歌曲靠
// ensureMissingLyricsTranslationButtonVisible（hasSupplementContent）强制保留
// translations_button 作为来源菜单入口，与“是否有翻译”无关；若把 LB 计入
// 翻译可用性，Apple 会在无翻译的 LB 歌曲菜单里渲染无效的「隐藏翻译」项。

internal fun AppleLyricsSupplementHooks.onlinePronunciationForNativeLine(
    line: Any?,
    preloadedLineText: String? = null,
    hasPreloadedLineText: Boolean = false,
): String? {
    if (
        line == null ||
        !presentsOnlinePronunciation(currentAppleLyricsSongId) ||
        !nativeOnlineTranslationStore.hasPronunciation(currentAppleLyricsSongId)
    ) {
        return null
    }
    if (shouldHideMandarinPronunciation()) return null
    val begin = (
        lyricsNativeCall(line, AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD) as? Number
        )?.toLong()
        ?: return null
    val end = (
        lyricsNativeCall(line, AppleMusicRuntimeMember.LYRICS_NATIVE_END_METHOD) as? Number
        )?.toLong()
        ?: return null
    val text = if (hasPreloadedLineText) {
        preloadedLineText
    } else {
        AppleLyricTextTransform.withRawReads {
            lyricsNativeCall(line, AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
                as? String
        }
    }
    return RomanizationPolicy.sanitize(
        originalText = text,
        pronunciation = nativeOnlineTranslationStore.pronunciation(
            songId = currentAppleLyricsSongId,
            begin = begin,
            end = end,
            text = text,
        ),
    )
}

internal fun AppleLyricsSupplementHooks.nativeOriginalLineText(line: Any?): String? {
    if (line == null) return null
    return nativeRawLineText(
        line,
        lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD),
    )
}

internal fun AppleLyricsSupplementHooks.nativeOriginalBackgroundLineText(line: Any?): String? {
    if (line == null) return null
    return nativeRawLineText(
        line,
        lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_BACKGROUND_TEXT_METHOD),
    )
}

internal fun AppleLyricsSupplementHooks.nativeRawLineText(line: Any, getter: String): String? =
    AppleLyricTextTransform.withRawReads {
        runCatching { AppleReflection.call(line, getter) as? String }.getOrNull()
    }

internal fun AppleLyricsSupplementHooks.nativeRawWordVectorText(vector: Any?): String? =
    AppleLyricTextTransform.withRawReads {
        nativeVectorItems(vector, limit = 256)
            .joinToString(separator = "") { word ->
                runCatching {
                    lyricsNativeCall(word, AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
                        as? String
                }.getOrNull().orEmpty()
            }
            .trim()
            .takeIf(String::isNotEmpty)
    }

/**
 * 供 `AppleSystemFontHooks` 逐字排版测量（`kka.Z`）使用的低开销字体分类采样：
 * - 不分配中间 `List`、不拼接整行字符串，仅解析字体策略真正依赖的两个判定
 *   （`shouldReplaceTextContent` 与 `shouldUseSystemCjkFallback`）；
 * - `needCjkCheck=false`（跟随系统字体）命中首个非空词即提前返回；
 * - `needCjkCheck=true`（仅跟随字重）命中首个含 CJK 词即提前返回，无 CJK 时返回首个非空词。
 */
internal fun AppleLyricsSupplementHooks.sampleRawWordVectorFontText(
    vector: Any?,
    needCjkCheck: Boolean,
): String? = AppleLyricTextTransform.withRawReads {
    vector ?: return@withRawReads null
    val size = minOf(nativeVectorSize(vector), 256)
    if (size <= 0) return@withRawReads null
    val getName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
    val ptrGetName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
    val textName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
    val getMethod = NativeLyricsWordReflectionCache.indexedGetMethod(vector.javaClass, getName)
        ?: return@withRawReads null
    var ptrGetMethod: Method? = null
    var textMethod: Method? = null
    var firstNonBlank: String? = null
    for (index in 0 until size) {
        val pointer = try {
            if (getMethod.takesLong) getMethod.method.invoke(vector, index.toLong())
            else getMethod.method.invoke(vector, index)
        } catch (_: Throwable) {
            continue
        } ?: continue
        val word = try {
            val pm = ptrGetMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(pointer.javaClass, ptrGetName)
                .also { ptrGetMethod = it }
            if (pm != null) pm.invoke(pointer) else pointer
        } catch (_: Throwable) {
            pointer
        } ?: pointer
        val cached = AppleNativeLyricTextCache.getRawOrMiss(word, AppleNativeLyricTextCache.SLOT_WORD_HTML)
        val wordText = if (cached !== AppleNativeLyricTextCache.MISS) {
            cached as? String
        } else {
            try {
                val tm = textMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(word.javaClass, textName)
                    .also { textMethod = it }
                tm?.invoke(word) as? String
            } catch (_: Throwable) {
                null
            }
        } ?: continue
        if (!AppleSystemFontWeightPolicy.shouldReplaceTextContent(wordText)) continue
        if (!needCjkCheck) return@withRawReads wordText
        if (AppleSystemFontWeightPolicy.shouldUseSystemCjkFallback(wordText)) {
            return@withRawReads wordText
        }
        if (firstNonBlank == null) firstNonBlank = wordText
    }
    firstNonBlank
}

internal fun AppleLyricsSupplementHooks.nativeRenderableWordBegins(vector: Any?): List<Int> =
    AppleLyricTextTransform.withRawReads {
        vector ?: return@withRawReads emptyList()
        val size = minOf(nativeVectorSize(vector), 256)
        if (size <= 0) return@withRawReads emptyList()
        val getName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
        val ptrGetName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
        val wsName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_WHITESPACE_METHOD)
        val textName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
        val beginName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD)
        val getMethod = NativeLyricsWordReflectionCache.indexedGetMethod(vector.javaClass, getName)
            ?: return@withRawReads emptyList()
        var ptrGetMethod: Method? = null
        var wsMethod: Method? = null
        var wsChecked = false
        var textMethod: Method? = null
        var beginMethod: Method? = null
        val out = ArrayList<Int>(size)
        for (index in 0 until size) {
            val pointer = try {
                if (getMethod.takesLong) getMethod.method.invoke(vector, index.toLong())
                else getMethod.method.invoke(vector, index)
            } catch (_: Throwable) {
                continue
            } ?: continue
            val word = try {
                val pm = ptrGetMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(pointer.javaClass, ptrGetName)
                    .also { ptrGetMethod = it }
                if (pm != null) pm.invoke(pointer) else pointer
            } catch (_: Throwable) {
                pointer
            } ?: pointer
            val wordClass = word.javaClass
            if (!wsChecked) {
                wsChecked = true
                wsMethod = NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, wsName)
            }
            val wm = wsMethod
            if (wm != null) {
                val isWhitespace = try {
                    wm.invoke(word) as? Boolean
                } catch (_: Throwable) {
                    null
                } == true
                if (isWhitespace) continue
            }
            val begin = try {
                val bm = beginMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, beginName)
                    .also { beginMethod = it }
                (bm?.invoke(word) as? Number)?.toInt()
            } catch (_: Throwable) {
                null
            }
            if (begin == null || begin < 0) continue
            if (wm == null) {
                // 仅在缺失 isWhitespace() 的降级模型上回退读取文本判空；原生 LyricsWordNative
                // 的 !isWhitespace && begin >= 0 已等价可渲染词，避免额外触发 getHtmlLineText JNI。
                val cached = AppleNativeLyricTextCache.getRawOrMiss(word, AppleNativeLyricTextCache.SLOT_WORD_HTML)
                val text = if (cached !== AppleNativeLyricTextCache.MISS) {
                    cached as? String
                } else {
                    try {
                        val tm = textMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, textName)
                            .also { textMethod = it }
                        tm?.invoke(word) as? String
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (text.isNullOrBlank()) continue
            }
            out.add(begin)
        }
        out
    }

/**
 * 单趟遍历原生发音词向量，同时提取完整拼接文本（供 `RomanizationPolicy.sanitize` 校验）
 * 与可渲染词的 `begin` 列表，消除 `getPronunciationWords` 对同一向量的二次反射遍历，
 * 并优先过滤 `isWhitespace` 以避免对空白词触发 `getHtmlLineText()`。
 */
internal fun AppleLyricsSupplementHooks.inspectNativePronunciationWordVector(
    vector: Any?,
): NativePronunciationVectorSummary = AppleLyricTextTransform.withRawReads {
    vector ?: return@withRawReads NativePronunciationVectorSummary(null, emptyList())
    val size = minOf(nativeVectorSize(vector), 256)
    if (size <= 0) return@withRawReads NativePronunciationVectorSummary(null, emptyList())
    val getName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
    val ptrGetName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
    val wsName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_WHITESPACE_METHOD)
    val textName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD)
    val beginName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD)
    val getMethod = NativeLyricsWordReflectionCache.indexedGetMethod(vector.javaClass, getName)
        ?: return@withRawReads NativePronunciationVectorSummary(null, emptyList())
    var ptrGetMethod: Method? = null
    var wsMethod: Method? = null
    var textMethod: Method? = null
    var beginMethod: Method? = null
    val textBuilder = StringBuilder(size * 6)
    val begins = ArrayList<Int>(size)
    for (index in 0 until size) {
        val pointer = try {
            if (getMethod.takesLong) getMethod.method.invoke(vector, index.toLong())
            else getMethod.method.invoke(vector, index)
        } catch (_: Throwable) {
            continue
        } ?: continue
        val word = try {
            val pm = ptrGetMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(pointer.javaClass, ptrGetName)
                .also { ptrGetMethod = it }
            if (pm != null) pm.invoke(pointer) else pointer
        } catch (_: Throwable) {
            pointer
        } ?: pointer
        val wordClass = word.javaClass
        val isWhitespace = try {
            val wm = wsMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, wsName)
                .also { wsMethod = it }
            wm?.invoke(word) as? Boolean
        } catch (_: Throwable) {
            null
        } == true
        if (isWhitespace) {
            textBuilder.append(' ')
            continue
        }
        val cached = AppleNativeLyricTextCache.getRawOrMiss(word, AppleNativeLyricTextCache.SLOT_WORD_HTML)
        val rawText = if (cached !== AppleNativeLyricTextCache.MISS) {
            cached as? String
        } else {
            try {
                val tm = textMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, textName)
                    .also { textMethod = it }
                tm?.invoke(word) as? String
            } catch (_: Throwable) {
                null
            }
        }
        if (!rawText.isNullOrEmpty()) {
            textBuilder.append(rawText)
        }
        if (!rawText.isNullOrBlank()) {
            val begin = try {
                val bm = beginMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, beginName)
                    .also { beginMethod = it }
                (bm?.invoke(word) as? Number)?.toInt()
            } catch (_: Throwable) {
                null
            }
            if (begin != null && begin >= 0) begins.add(begin)
        }
    }
    val combined = textBuilder.toString().trim().takeIf(String::isNotEmpty)
    NativePronunciationVectorSummary(combined, begins)
}

/** 单趟检查向量中是否存在重复的非负 `begin`，命中即短路且零列表分配。 */
internal fun AppleLyricsSupplementHooks.hasSharedNativeWordBegin(vector: Any?, limit: Int = 256): Boolean =
    AppleLyricTextTransform.withRawReads {
        vector ?: return@withRawReads false
        val size = minOf(nativeVectorSize(vector), limit)
        if (size < 2) return@withRawReads false
        val getName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
        val ptrGetName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
        val beginName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD)
        val getMethod = NativeLyricsWordReflectionCache.indexedGetMethod(vector.javaClass, getName)
            ?: return@withRawReads false
        var ptrGetMethod: Method? = null
        var beginMethod: Method? = null
        val seen = HashSet<Int>(size * 2)
        for (index in 0 until size) {
            val pointer = try {
                if (getMethod.takesLong) getMethod.method.invoke(vector, index.toLong())
                else getMethod.method.invoke(vector, index)
            } catch (_: Throwable) {
                continue
            } ?: continue
            val word = try {
                val pm = ptrGetMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(pointer.javaClass, ptrGetName)
                    .also { ptrGetMethod = it }
                if (pm != null) pm.invoke(pointer) else pointer
            } catch (_: Throwable) {
                pointer
            } ?: pointer
            val begin = try {
                val bm = beginMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(word.javaClass, beginName)
                    .also { beginMethod = it }
                (bm?.invoke(word) as? Number)?.toInt()
            } catch (_: Throwable) {
                null
            } ?: continue
            if (begin >= 0 && !seen.add(begin)) return@withRawReads true
        }
        false
    }

/** 快速单趟检查是否存在重复 `begin` 或 `wordId`（Debug 诊断前哨，无重复时零对象分配）。 */
internal fun AppleLyricsSupplementHooks.hasDuplicateNativeWordBeginOrId(vector: Any?, limit: Int = 32): Boolean =
    AppleLyricTextTransform.withRawReads {
        vector ?: return@withRawReads false
        val size = minOf(nativeVectorSize(vector), limit)
        if (size < 2) return@withRawReads false
        val getName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
        val ptrGetName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
        val beginName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD)
        val wordIdName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_WORD_ID_METHOD)
        val getMethod = NativeLyricsWordReflectionCache.indexedGetMethod(vector.javaClass, getName)
            ?: return@withRawReads false
        var ptrGetMethod: Method? = null
        var beginMethod: Method? = null
        var wordIdMethod: Method? = null
        val seenBegins = HashSet<Int>(size * 2)
        val seenIds = HashSet<Int>(size * 2)
        for (index in 0 until size) {
            val pointer = try {
                if (getMethod.takesLong) getMethod.method.invoke(vector, index.toLong())
                else getMethod.method.invoke(vector, index)
            } catch (_: Throwable) {
                continue
            } ?: continue
            val word = try {
                val pm = ptrGetMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(pointer.javaClass, ptrGetName)
                    .also { ptrGetMethod = it }
                if (pm != null) pm.invoke(pointer) else pointer
            } catch (_: Throwable) {
                pointer
            } ?: pointer
            val wordClass = word.javaClass
            val begin = try {
                val bm = beginMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, beginName)
                    .also { beginMethod = it }
                (bm?.invoke(word) as? Number)?.toInt()
            } catch (_: Throwable) {
                null
            }
            val wid = try {
                val idm = wordIdMethod ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, wordIdName)
                    .also { wordIdMethod = it }
                (idm?.invoke(word) as? Number)?.toInt()
            } catch (_: Throwable) {
                null
            }
            if (begin != null && begin >= 0 && !seenBegins.add(begin)) return@withRawReads true
            if (wid != null && wid >= 0 && !seenIds.add(wid)) return@withRawReads true
        }
        false
    }

internal fun AppleLyricsSupplementHooks.nativeSongId(songNative: Any?): String? = songNative?.let { song ->
    runCatching {
        lyricsNativeCall(song, AppleMusicRuntimeMember.LYRICS_SONG_ADAM_ID_METHOD)?.toString()
    }.getOrNull()?.takeIf(String::isNotBlank)
}

internal fun AppleLyricsSupplementHooks.nativePronunciationLanguages(songNative: Any?): List<String> =
    nativeVectorStrings(
        songNative?.let { song ->
            runCatching {
                lyricsNativeCall(
                    song,
                    AppleMusicRuntimeMember.LYRICS_NATIVE_SONG_PRONUNCIATION_LANGUAGES_METHOD,
                )
            }.getOrNull()
        }
    )

internal fun AppleLyricsSupplementHooks.nativeVectorItems(vector: Any?, limit: Int): List<Any> {
    vector ?: return emptyList()
    val size = minOf(nativeVectorSize(vector), limit)
    if (size <= 0) return emptyList()
    val getMethod = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
    val ptrGetMethod = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
    val result = ArrayList<Any>(size)
    for (index in 0 until size) {
        val pointer = runCatching {
            AppleReflection.callIndexed(vector, getMethod, index)
        }.getOrNull() ?: continue
        val value = runCatching {
            AppleReflection.call(pointer, ptrGetMethod)
        }.getOrNull() ?: pointer
        result.add(value)
    }
    return result
}

internal fun AppleLyricsSupplementHooks.nativeVectorStrings(vector: Any?, limit: Int = 16): List<String> {
    vector ?: return emptyList()
    val size = minOf(nativeVectorSize(vector), limit)
    if (size <= 0) return emptyList()
    val getMethod = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD)
    val result = ArrayList<String>(size)
    for (index in 0 until size) {
        val value = runCatching {
            AppleReflection.callIndexed(vector, getMethod, index) as? String
        }.getOrNull()?.takeIf(String::isNotBlank)
        if (value != null) result.add(value)
    }
    return result
}

internal fun AppleLyricsSupplementHooks.nativeVectorSize(vector: Any?): Int {
    vector ?: return 0
    val sizeName = lyricsRuntimeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_SIZE_METHOD)
    val method = NativeLyricsWordReflectionCache.sizeMethod(vector.javaClass, sizeName) ?: return 0
    return try {
        (method.invoke(vector) as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
    } catch (_: Throwable) {
        0
    }
}
