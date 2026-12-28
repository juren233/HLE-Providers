/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.annotation.SuppressLint
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.content.Intent
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.graphics.Rect
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.text.style.TypefaceSpan
import android.util.Log
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import com.juren233.hyperlyricsenhanced.contract.AppleMusicPreferenceKeys
import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.AppleLyricsBlurPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.ApplePronunciationVisibilityPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.AppleSystemFontWeightPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.RomanizationPolicy
import com.juren233.hyperlyricsenhanced.lyric.model.Song as LocalSong
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderCall
import com.juren233.hle.providers.applemusic.xposed.util.extensions.ScreenStateMonitor
import com.juren233.hle.providers.applemusic.xposed.util.extensions.inflate
import com.juren233.hle.providers.applemusic.xposed.util.extensions.json
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleContentLocalizationHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleDebugNetworkHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleFrameworkMetadataHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.ApplePlaybackHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.FunctionalAppleMusicHookModule
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleOnlineSourceMenuHooks
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalReentryGuard
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalStack
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.ProviderConstants
import io.github.proify.lyricon.provider.ProviderLogo
import io.github.proify.lyricon.provider.RemotePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun AppleLyricsBlurHooks.appleLyricsChildTopY(view: View): Float =
    view.top + view.translationY

internal fun AppleLyricsBlurHooks.appleLyricsChildBottomY(view: View): Float =
    view.bottom + view.translationY

internal fun AppleLyricsBlurHooks.appleLyricsRecyclerScrollState(recyclerView: Any): Int =
    runCatching {
        (AppleReflection.call(recyclerView, "getScrollState") as? Number)?.toInt()
    }.getOrNull() ?: AppleLyricsBlurHooks.APPLE_LYRICS_SCROLL_STATE_IDLE

private val activePositionsMethodCache = ConcurrentHashMap<Class<*>, Method>()
private val missingActivePositionsClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

internal fun AppleLyricsBlurHooks.appleLyricsActiveAdapterPositions(adapter: Any): Set<Int> {
    val result = LinkedHashSet<Int>(4)
    fillAppleLyricsActiveAdapterPositions(adapter, result)
    return if (result.isEmpty()) emptySet() else result
}

internal fun AppleLyricsBlurHooks.fillAppleLyricsActiveAdapterPositions(
    adapter: Any,
    out: MutableSet<Int>,
) {
    out.clear()
    val clazz = adapter.javaClass
    var method = activePositionsMethodCache[clazz]
    if (method == null) {
        if (clazz in missingActivePositionsClasses) return
        val methodName = runCatching {
            lyricsAdapterMember(
                adapter,
                AppleMusicRuntimeMember.LYRICS_ADAPTER_ACTIVE_POSITIONS_METHOD,
            )
        }.getOrNull() ?: return
        method = generateSequence(clazz) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { candidate ->
                candidate.name == methodName &&
                    !Modifier.isStatic(candidate.modifiers) &&
                    candidate.parameterCount == 0
            }
            ?.apply { isAccessible = true }
        if (method != null) {
            activePositionsMethodCache[clazz] = method
        } else {
            missingActivePositionsClasses.add(clazz)
            return
        }
    }
    val raw = try {
        method.invoke(adapter) as? Iterable<*>
    } catch (_: Throwable) {
        null
    } ?: return
    for (item in raw) {
        val pos = (item as? Number)?.toInt() ?: continue
        if (pos >= 0) out.add(pos)
    }
}

internal fun AppleLyricsBlurHooks.appleLyricsLineBeginMs(
    adapter: Any,
    lyrics: Any,
    lineIndex: Int,
): Long? = runCatching {
    val linePointer = AppleReflection.call(
        lyrics,
        lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LINE_AT_METHOD),
        lineIndex,
    ) ?: return@runCatching null
    val nativeLine = AppleReflection.call(
        linePointer,
        lyricsNativeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD),
    ) ?: return@runCatching null
    (AppleReflection.call(
        nativeLine,
        lyricsNativeMember(AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD),
    ) as? Number)?.toLong()
}.getOrNull()

internal fun AppleLyricsBlurHooks.appleLyricsFirstLineBeginMs(adapter: Any): Long? = runCatching {
    val lyrics = AppleReflection.call(
        adapter,
        lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LYRICS_METHOD),
    ) ?: return@runCatching null
    val lineCount = (
        AppleReflection.call(
            lyrics,
            lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LINE_COUNT_METHOD),
        ) as? Number
        )?.toInt()
        ?: return@runCatching null
    if (lineCount <= 0) return@runCatching null
    appleLyricsLineBeginMs(adapter, lyrics, 0)
}.getOrNull()

internal fun AppleLyricsBlurHooks.appleLyricsAdapterPositionForPlayback(
    adapter: Any,
    playbackPositionMs: Long,
): Int? = runCatching {
    val lyrics = AppleReflection.call(
        adapter,
        lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LYRICS_METHOD),
    ) ?: return@runCatching null
    val lineCount = (AppleReflection.call(
        lyrics,
        lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LINE_COUNT_METHOD),
    ) as? Number)?.toInt() ?: return@runCatching null
    if (lineCount <= 0) return@runCatching null
    val itemCount = appleRecyclerAdapterItemCount(adapter)
    selectAppleLyricsPlaybackAdapterPosition(
        lineBeginsMs = (0 until lineCount).map { lineIndex ->
            appleLyricsLineBeginMs(adapter, lyrics, lineIndex)
        },
        playbackPositionMs = playbackPositionMs,
        itemCount = itemCount,
    )
}.getOrNull()

/**
 * Returns a compact, debug-only view of the adapter's lyric time axis and the
 * adapter positions that are relevant to the current layout. Adapter positions
 * are deliberately not assumed to equal lyric indexes: both the direct position
 * probes and the complete logical begin-time list are emitted so that a later
 * diagnosis can prove or falsify that assumption from runtime evidence.
 */
internal fun AppleLyricsBlurHooks.appleLyricsAdapterDebugSnapshot(
    adapter: Any,
    relevantPositions: Iterable<Int> = emptyList(),
    playbackPositionMs: Long? = null,
): String {
    val active = appleLyricsActiveAdapterPositions(adapter).sorted()
    val itemCount = runCatching {
        (AppleReflection.call(adapter, "getItemCount") as? Number)?.toInt()
    }.getOrNull() ?: 0
    val lyrics = runCatching {
        AppleReflection.call(
            adapter,
            lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LYRICS_METHOD),
        )
    }.getOrNull()
    val lineCount = lyrics?.let {
        runCatching {
            (AppleReflection.call(
                it,
                lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LINE_COUNT_METHOD),
            ) as? Number)?.toInt()
        }.getOrNull()
    } ?: 0
    val logicalBegins = if (lyrics == null || lineCount <= 0) {
        emptyList()
    } else {
        (0 until lineCount.coerceAtMost(256)).mapNotNull { index ->
            appleLyricsLineBeginMs(adapter, lyrics, index)?.let { index to it }
        }
    }
    val playbackLine = playbackPositionMs?.let { position ->
        logicalBegins.indexOfLast { (_, begin) -> begin <= position }
            .takeIf { it >= 0 }
            ?.let { logicalBegins[it].first }
    }
    val positions = (relevantPositions.asSequence() + active.asSequence())
        .filter { it >= 0 }
        .distinct()
        .sorted()
        .take(48)
        .toList()
    val viewTypes = positions.joinToString(",") { position ->
        val viewType = appleLyricsAdapterItemViewType(adapter, position)
        "$position:${viewType ?: "?"}"
    }
    val directBegins = if (lyrics == null) {
        emptyList()
    } else {
        positions.mapNotNull { position ->
            appleLyricsLineBeginMs(adapter, lyrics, position)?.let { "$position:$it" }
        }
    }
    val logicalSample = logicalBegins
        .take(16)
        .joinToString(",") { (index, begin) -> "$index:$begin" }
    return "adapter=${adapter.javaClass.name}@${System.identityHashCode(adapter)}," +
        "itemCount=$itemCount,active=$active,viewTypes=[$viewTypes]," +
        "logicalLineCount=$lineCount,logicalBegins=[$logicalSample]," +
        "directPositionBegins=[${directBegins.joinToString(",")}]," +
        "playback=${playbackPositionMs ?: "none"},playbackLine=$playbackLine"
}

internal fun AppleLyricsBlurHooks.appleLyricsCurrentPlaybackPositionMs(): Long? = playbackHooks().currentPositionMs()

internal fun AppleLyricsBlurHooks.appleLyricsVisiblePositionedChildren(
    recyclerView: View,
): List<Pair<Int, View>> {
    val container = recyclerView as? ViewGroup ?: return emptyList()
    return buildList {
        repeat(container.childCount) { index ->
            val child = container.getChildAt(index)
                ?.takeIf {
                    it.visibility == View.VISIBLE && it.width > 0 && it.height > 0
                }
                ?: return@repeat
            appleLyricsChildAdapterPosition(recyclerView, child)
                .takeIf { it >= 0 }
                ?.let { position -> add(position to child) }
        }
    }
}

internal fun AppleLyricsBlurHooks.appleLyricsInstrumentalAdapterPositions(
    adapter: Any,
    positionedChildren: List<Pair<Int, View>>,
): Set<Int> = positionedChildren.mapNotNull { (position, child) ->
    position.takeIf {
        appleLyricsAdapterItemViewType(adapter, position) == 2 ||
            appleLyricsIsInstrumentalIndicator(child)
    }
}.toSet()

internal fun AppleLyricsBlurHooks.appleLyricsWritersCreditsAdapterPositions(
    adapter: Any,
    positionedChildren: List<Pair<Int, View>>,
): Set<Int> = positionedChildren.mapNotNull { (position, _) ->
    position.takeIf { appleLyricsAdapterItemViewType(adapter, position) == 1 }
}.toSet()

private val itemViewTypeMethodCache = ConcurrentHashMap<Class<*>, Method>()
private val missingItemViewTypeClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

@Volatile
private var cachedInstrumentalRootId: Int = -1

internal fun AppleLyricsBlurHooks.resolveAppleLyricsItemViewTypeMethod(adapter: Any): Method? {
    val clazz = adapter.javaClass
    itemViewTypeMethodCache[clazz]?.let { return it }
    if (clazz in missingItemViewTypeClasses) return null
    val profiledName = runCatching {
        lyricsAdapterMember(
            adapter,
            AppleMusicRuntimeMember.LYRICS_ADAPTER_ITEM_VIEW_TYPE_METHOD,
        )
    }.getOrNull()
    val names = if (profiledName != null && profiledName != "getItemViewType") {
        arrayOf(profiledName, "getItemViewType")
    } else {
        arrayOf("getItemViewType")
    }
    for (name in names) {
        val resolved = generateSequence(clazz) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.name == name &&
                    !Modifier.isStatic(method.modifiers) &&
                    method.returnType == Int::class.javaPrimitiveType &&
                    method.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            }
            ?.apply { isAccessible = true }
        if (resolved != null) {
            itemViewTypeMethodCache[clazz] = resolved
            missingItemViewTypeClasses.remove(clazz)
            return resolved
        }
    }
    missingItemViewTypeClasses.add(clazz)
    return null
}

internal fun AppleLyricsBlurHooks.appleLyricsAdapterItemViewType(adapter: Any, position: Int): Int? {
    val method = resolveAppleLyricsItemViewTypeMethod(adapter) ?: return null
    return runCatching {
        (method.invoke(adapter, position) as? Number)?.toInt()
    }.getOrNull()
}

internal fun AppleLyricsBlurHooks.appleLyricsIsInstrumentalIndicator(view: View): Boolean {
    var rootId = cachedInstrumentalRootId
    if (rootId < 0) {
        rootId = runCatching {
            view.resources.getIdentifier(
                "lyrics_instrumental_root",
                "id",
                AppleLyricsBlurHooks.APPLE_MUSIC_PACKAGE,
            )
        }.getOrDefault(0)
        cachedInstrumentalRootId = rootId
    }
    return rootId != 0 && view.findViewById<View>(rootId) != null
}

private val missingChildAdapterPositionClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

internal fun findNamedAppleLyricsChildAdapterPositionMethod(clazz: Class<*>): Method? =
    generateSequence(clazz) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method ->
            method.name == "getChildAdapterPosition" &&
                !Modifier.isStatic(method.modifiers) &&
                method.returnType == Int::class.javaPrimitiveType &&
                method.parameterTypes.contentEquals(arrayOf(View::class.java))
        }
        ?.apply { isAccessible = true }

internal fun AppleLyricsBlurHooks.resolveAppleLyricsChildAdapterPositionMethod(clazz: Class<*>): Method? {
    blurState.childAdapterPositionMethod(clazz)?.let { return it }
    if (clazz in missingChildAdapterPositionClasses) return null
    val resolved = findNamedAppleLyricsChildAdapterPositionMethod(clazz)
        ?: findAppleLyricsChildAdapterPositionMethod(clazz)
    if (resolved != null) {
        blurState.rememberChildAdapterPositionMethod(clazz, resolved)
        missingChildAdapterPositionClasses.remove(clazz)
        return resolved
    }
    missingChildAdapterPositionClasses.add(clazz)
    return null
}

internal fun AppleLyricsBlurHooks.appleLyricsChildAdapterPosition(recyclerView: Any, child: View): Int {
    val recyclerViewAsView = recyclerView as? View ?: return -1
    val method = resolveAppleLyricsChildAdapterPositionMethod(recyclerViewAsView.javaClass) ?: return -1
    return runCatching {
        val target = if (Modifier.isStatic(method.modifiers)) null else recyclerViewAsView
        (method.invoke(target, child) as? Number)?.toInt()
    }.getOrNull()?.takeIf { it >= 0 } ?: -1
}

internal fun AppleLyricsBlurHooks.findAppleLyricsChildAdapterPositionMethod(clazz: Class<*>): Method? =
    generateSequence(clazz) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method ->
            Modifier.isStatic(method.modifiers) &&
                method.returnType == Int::class.javaPrimitiveType &&
                method.parameterTypes.contentEquals(arrayOf(View::class.java))
        }
        ?.apply { isAccessible = true }

internal fun AppleLyricsBlurHooks.appleLyricsChildViewHolder(recyclerView: Any, child: View): Any? {
    val recyclerViewAsView = recyclerView as? View ?: return null
    val methods = blurState.childViewHolderMethods(recyclerViewAsView.javaClass)
        ?: findAppleLyricsChildViewHolderMethods(recyclerViewAsView.javaClass).also {
            blurState.rememberChildViewHolderMethods(recyclerViewAsView.javaClass, it)
        }
    for (method in methods) {
        val holder = runCatching { method.invoke(recyclerView, child) }.getOrNull()
        if (holder != null) return holder
    }
    return null
}

internal fun AppleLyricsBlurHooks.findAppleLyricsChildViewHolderMethods(clazz: Class<*>): List<Method> {
    val named = generateSequence(clazz) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method ->
            method.name == "getChildViewHolder" &&
                !Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.contentEquals(arrayOf(View::class.java))
        }
        ?.apply { isAccessible = true }
    val obfuscated = generateSequence(clazz) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .filter { method ->
            method !== named &&
                !Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.contentEquals(arrayOf(View::class.java)) &&
                // The host bundles an obfuscated androidx whose ViewHolder is RecyclerView$<x>;
                // class identity against our own androidx copy is not usable here.
                method.returnType.name.startsWith(clazz.name + "$")
        }
        .map { it.apply { isAccessible = true } }
        .toList()
    return if (named != null) listOf(named) + obfuscated else obfuscated
}

/**
 * Apple 的歌词 holder 用 String 字段缓存上一轮绑定文本；缓存命中时 `onBindViewHolder`
 * 会整段跳过翻译/发音行的可见性更新。清空这些缓存可强制下一轮重绑重新判断。
 */
internal fun clearAppleLyricsHolderTextCaches(holder: Any): Int {
    var cleared = 0
    generateSequence(holder.javaClass) { it.superclass }
        .takeWhile { it != Any::class.java }
        .forEach { clazz ->
            clazz.declaredFields.forEach { field ->
                if (
                    field.type == String::class.java &&
                    !Modifier.isStatic(field.modifiers)
                ) {
                    runCatching {
                        field.isAccessible = true
                        field.set(holder, null)
                        cleared++
                    }
                }
            }
        }
    return cleared
}

internal fun AppleLyricsBlurHooks.logAppleLyricsBlurDiagnostic(
    recyclerView: View,
    state: AppleLyricsBlurRuntimeState,
    stage: String,
    mode: Int,
    adapter: Any? = null,
    activePositions: Set<Int> = emptySet(),
    instrumentalPositions: Set<Int> = emptySet(),
    writersCreditsPositions: Set<Int> = emptySet(),
    focusPositions: Set<Int> = activePositions,
    positionedChildren: List<Pair<Int, View>> = emptyList(),
    radiusByPosition: Map<Int, Int> = emptyMap(),
    deferredBlurPositions: Set<Int> = emptySet(),
    outgoingBottomByPosition: Map<Int, Int> = emptyMap(),
    currentZoneTopByPosition: Map<Int, Int> = emptyMap(),
    currentPositionMs: Long? = null,
    firstLineBeginMs: Long? = null,
) {
    if (!AppleProviderEnvironment.diagnosticsEnabled) return
    val visiblePositions = positionedChildren.map(Pair<Int, View>::first)
    val nativeRenderEffectCount = positionedChildren.count { (_, child) ->
        appleLyricsHasNativeRenderEffect(child)
    }
    val signature = listOf(
        stage,
        mode,
        adapter?.javaClass?.name,
        appleLyricsRecyclerScrollState(recyclerView),
        activePositions.sorted(),
        instrumentalPositions.sorted(),
        writersCreditsPositions.sorted(),
        focusPositions.sorted(),
        visiblePositions,
        state.suspendedForScroll,
        state.settledAnchorTopY?.roundToInt(),
        state.pendingProgrammaticRecenterPosition,
        radiusByPosition,
        deferredBlurPositions.sorted(),
        currentZoneTopByPosition,
        firstLineBeginMs,
        nativeRenderEffectCount,
    ).joinToString("|")
    if (state.lastDiagnosticSignature == signature) return
    state.lastDiagnosticSignature = signature
    ProviderLogger.diagnostic(
        "Apple lyrics blur: stage=$stage, mode=$mode, " +
            "adapter=${adapter?.javaClass?.name ?: "none"}, " +
            "scrollState=${appleLyricsRecyclerScrollState(recyclerView)}, " +
            "active=${activePositions.sorted()}, " +
            "instrumental=${instrumentalPositions.sorted()}, " +
            "writers=${writersCreditsPositions.sorted()}, " +
            "focus=${focusPositions.sorted()}, visible=$visiblePositions, " +
            "suspended=${state.suspendedForScroll}, " +
            "anchor=${state.settledAnchorTopY?.roundToInt() ?: "none"}, " +
            "pendingRecenter=${state.pendingProgrammaticRecenterPosition ?: "none"}, " +
            "deferred=${deferredBlurPositions.sorted()}, " +
            "outgoingBottom=$outgoingBottomByPosition, " +
            "currentZoneTop=$currentZoneTopByPosition, radii=$radiusByPosition, " +
            "currentPosition=$currentPositionMs, firstLineBegin=$firstLineBeginMs, " +
            "nativeEffects=$nativeRenderEffectCount"
    )
}

internal fun AppleLyricsBlurHooks.findAppleLyricsScrollToPositionWithOffsetMethod(clazz: Class<*>): Method? {
    runCatching {
        AppleReflection.findMethod(
            clazz,
            "scrollToPositionWithOffset",
            parameterCount = 2,
        )
    }.getOrNull()?.takeIf { method ->
        method.returnType == Void.TYPE &&
            method.parameterTypes.contentEquals(
                arrayOf(
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            )
    }?.let { return it }

    return generateSequence(clazz) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method ->
            Modifier.isPublic(method.modifiers) &&
                !Modifier.isStatic(method.modifiers) &&
                !Modifier.isFinal(method.modifiers) &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.contentEquals(
                    arrayOf(
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    )
                )
        }
        ?.apply { isAccessible = true }
}

internal const val APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE = 16
internal const val APPLE_LYRICS_IDLE_PREFETCH_LOOKAHEAD = 4
internal const val APPLE_LYRICS_IDLE_PREFETCH_SETTLE_DELAY_MS = 600L
internal const val APPLE_LYRICS_IDLE_PREFETCH_STEP_DELAY_MS = 220L
internal const val APPLE_LYRICS_IDLE_PREFETCH_ANIMATOR_RETRY_MS = 120L
internal const val APPLE_LYRICS_IDLE_PREFETCH_MAX_ANIMATOR_RETRIES = 6
internal const val APPLE_LYRICS_IDLE_PREFETCH_COLD_THRESHOLD_NS = 1_500_000L

private val setItemViewCacheSizeMethodCache = ConcurrentHashMap<Class<*>, Method>()
private val missingSetItemViewCacheSizeClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

private val gapWorkerPrefetchMethodCache = ConcurrentHashMap<Class<*>, Method>()
private val missingGapWorkerPrefetchClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

private val itemAnimatorIsRunningMethodCache = ConcurrentHashMap<Class<*>, Method>()
private val missingItemAnimatorIsRunningClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

private val lyricsAdapterLyricsMethodCache = ConcurrentHashMap<Class<*>, Method>()
private val missingLyricsAdapterLyricsClasses =
    Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

internal fun resolveAppleRecyclerSetItemViewCacheSizeMethod(clazz: Class<*>): Method? {
    setItemViewCacheSizeMethodCache[clazz]?.let { return it }
    if (clazz in missingSetItemViewCacheSizeClasses) return null
    val resolved = generateSequence(clazz) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method ->
            method.name == "setItemViewCacheSize" &&
                !Modifier.isStatic(method.modifiers) &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }
        ?.apply { isAccessible = true }
    if (resolved != null) {
        setItemViewCacheSizeMethodCache[clazz] = resolved
        missingSetItemViewCacheSizeClasses.remove(clazz)
        return resolved
    }
    missingSetItemViewCacheSizeClasses.add(clazz)
    return null
}

/**
 * 结构化解析 AndroidX `GapWorker.prefetchPositionWithDeadline(RecyclerView, int, long)`：
 * 从 `RecyclerView` 继承链中寻找实现 `Runnable` 的字段类型，并在其声明的静态方法中匹配
 * 唯一 `(RecyclerView, int, long) -> non-void` 签名，避免硬编码任何混淆类名或方法名。
 */
internal fun resolveAppleRecyclerGapWorkerPrefetchMethod(recyclerClass: Class<*>): Method? {
    gapWorkerPrefetchMethodCache[recyclerClass]?.let { return it }
    if (recyclerClass in missingGapWorkerPrefetchClasses) return null
    val resolved = generateSequence(recyclerClass) { it.superclass }
        .flatMap { owner -> owner.declaredFields.asSequence() }
        .map { it.type }
        .distinct()
        .filter { candidate ->
            !candidate.isPrimitive &&
                Runnable::class.java.isAssignableFrom(candidate)
        }
        .mapNotNull { workerClass ->
            workerClass.declaredMethods.firstOrNull { method ->
                Modifier.isStatic(method.modifiers) &&
                    method.returnType != Void.TYPE &&
                    method.parameterTypes.size == 3 &&
                    method.parameterTypes[0].isAssignableFrom(recyclerClass) &&
                    method.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    method.parameterTypes[2] == Long::class.javaPrimitiveType
            }?.apply { isAccessible = true }
        }
        .firstOrNull()
    if (resolved != null) {
        gapWorkerPrefetchMethodCache[recyclerClass] = resolved
        missingGapWorkerPrefetchClasses.remove(recyclerClass)
        return resolved
    }
    missingGapWorkerPrefetchClasses.add(recyclerClass)
    return null
}

internal fun resolveAppleRecyclerItemAnimatorIsRunningMethod(animatorClass: Class<*>): Method? {
    itemAnimatorIsRunningMethodCache[animatorClass]?.let { return it }
    if (animatorClass in missingItemAnimatorIsRunningClasses) return null
    val named = generateSequence(animatorClass) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { method ->
            method.name == "isRunning" &&
                !Modifier.isStatic(method.modifiers) &&
                method.parameterCount == 0 &&
                method.returnType == Boolean::class.javaPrimitiveType
        }
        ?.apply { isAccessible = true }
    if (named != null) {
        itemAnimatorIsRunningMethodCache[animatorClass] = named
        missingItemAnimatorIsRunningClasses.remove(animatorClass)
        return named
    }
    val abstractFallback = generateSequence(animatorClass) { it.superclass }
        .mapNotNull { owner ->
            val candidates = owner.declaredMethods.filter { method ->
                Modifier.isAbstract(method.modifiers) &&
                    !Modifier.isStatic(method.modifiers) &&
                    method.parameterCount == 0 &&
                    method.returnType == Boolean::class.javaPrimitiveType
            }
            candidates.singleOrNull()?.apply { isAccessible = true }
        }
        .firstOrNull()
    if (abstractFallback != null) {
        itemAnimatorIsRunningMethodCache[animatorClass] = abstractFallback
        missingItemAnimatorIsRunningClasses.remove(animatorClass)
        return abstractFallback
    }
    missingItemAnimatorIsRunningClasses.add(animatorClass)
    return null
}

internal fun isAppleRecyclerItemAnimatorRunning(recyclerView: View): Boolean {
    val animator = runCatching {
        AppleReflection.call(recyclerView, "getItemAnimator")
    }.getOrNull() ?: return false
    val method = resolveAppleRecyclerItemAnimatorIsRunningMethod(animator.javaClass) ?: return false
    return runCatching { method.invoke(animator) as? Boolean }.getOrNull() == true
}

internal fun AppleLyricsBlurHooks.appleLyricsAdapterLyricsIdentity(adapter: Any): Int {
    val clazz = adapter.javaClass
    var method = lyricsAdapterLyricsMethodCache[clazz]
    if (method == null) {
        if (clazz in missingLyricsAdapterLyricsClasses) return 0
        val methodName = runCatching {
            lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LYRICS_METHOD)
        }.getOrNull() ?: return 0
        method = generateSequence(clazz) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { candidate ->
                candidate.name == methodName &&
                    !Modifier.isStatic(candidate.modifiers) &&
                    candidate.parameterCount == 0
            }
            ?.apply { isAccessible = true }
        if (method != null) {
            lyricsAdapterLyricsMethodCache[clazz] = method
        } else {
            missingLyricsAdapterLyricsClasses.add(clazz)
            return 0
        }
    }
    val lyrics = runCatching { method.invoke(adapter) }.getOrNull() ?: return 0
    return System.identityHashCode(lyrics)
}

/**
 * 将歌词页 `RecyclerView` 视图缓存由默认 2 槽提升至 [APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE]，
 * 防止 `ty9` 预测布局在屏底预绑的 2–3 行立即被驱逐进 `RecycledViewPool` 并在下次切句重头膨胀。
 */
internal fun AppleLyricsBlurHooks.ensureAppleLyricsRecyclerViewCacheSize(recyclerView: View) {
    val shouldConfigure = blurState.withRuntimeState(recyclerView) { state ->
        if (state.viewCacheConfigured) {
            false
        } else {
            state.viewCacheConfigured = true
            true
        }
    }
    if (!shouldConfigure) return
    val method = resolveAppleRecyclerSetItemViewCacheSizeMethod(recyclerView.javaClass) ?: return
    val ok = runCatching {
        method.invoke(recyclerView, APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE)
    }.isSuccess
    if (ok && AppleProviderEnvironment.diagnosticsEnabled) {
        ProviderLogger.diagnostic(
            "Apple Music 歌词列表视图缓存已提升: recycler=${recyclerView.javaClass.simpleName}@" +
                "${System.identityHashCode(recyclerView)}, cacheSize=$APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE"
        )
    }
}

internal fun AppleLyricsBlurHooks.cancelAppleLyricsIdlePrefetch(
    recyclerView: View,
    clearPositions: Boolean = false,
) {
    val pending = blurState.withExistingRuntimeState(recyclerView) { state ->
        val current = state.pendingIdlePrefetch
        state.pendingIdlePrefetch = null
        state.idlePrefetchAnimatorRetries = 0
        if (clearPositions) {
            state.prefetchedAdapterRef = null
            state.prefetchedLyricsIdentity = 0
            state.prefetchedItemCount = -1
            state.prefetchedPositions.clear()
        }
        current
    }
    pending?.let(recyclerView::removeCallbacks)
}

internal fun AppleLyricsBlurHooks.scheduleAppleLyricsIdlePrefetch(
    recyclerView: View,
    delayMs: Long = APPLE_LYRICS_IDLE_PREFETCH_SETTLE_DELAY_MS,
) {
    if (!recyclerView.isAttachedToWindow) return
    val viewRef = WeakReference(recyclerView)
    val runnable = object : Runnable {
        override fun run() {
            val target = viewRef.get() ?: return
            val isCurrent = blurState.withExistingRuntimeState(target) { state ->
                if (state.pendingIdlePrefetch === this) {
                    state.pendingIdlePrefetch = null
                    true
                } else {
                    false
                }
            } == true
            if (!isCurrent) return
            runAppleLyricsIdlePrefetchStep(target)
        }
    }
    val previous = blurState.withRuntimeState(recyclerView) { state ->
        val prev = state.pendingIdlePrefetch
        state.pendingIdlePrefetch = runnable
        prev
    }
    previous?.let(recyclerView::removeCallbacks)
    recyclerView.postDelayed(runnable, delayMs.coerceAtLeast(0L))
}

private val lyricsPrefetchVisibleRectScratch = ThreadLocal.withInitial { Rect() }

internal fun AppleLyricsBlurHooks.runAppleLyricsIdlePrefetchStep(recyclerView: View) {
    if (!recyclerView.isAttachedToWindow || !recyclerView.isShown) return
    if (recyclerView.width <= 0 || recyclerView.height <= 0) return
    val visibleRect = lyricsPrefetchVisibleRectScratch.get()!!
    if (!recyclerView.getGlobalVisibleRect(visibleRect) ||
        visibleRect.width() <= 0 ||
        visibleRect.height() <= 0
    ) return
    if (recyclerView.isLayoutRequested || recyclerView.isInLayout) return
    val container = recyclerView as? ViewGroup ?: return
    if (container.childCount <= 0) return
    if (appleLyricsRecyclerScrollState(recyclerView) != AppleLyricsBlurHooks.APPLE_LYRICS_SCROLL_STATE_IDLE) {
        return
    }
    val suspended = blurState.withExistingRuntimeState(recyclerView) { it.suspendedForScroll } == true
    if (suspended) return

    if (isAppleRecyclerItemAnimatorRunning(recyclerView)) {
        val retry = blurState.withRuntimeState(recyclerView) { state ->
            if (state.idlePrefetchAnimatorRetries < APPLE_LYRICS_IDLE_PREFETCH_MAX_ANIMATOR_RETRIES) {
                state.idlePrefetchAnimatorRetries += 1
                true
            } else {
                state.idlePrefetchAnimatorRetries = 0
                false
            }
        }
        if (retry) {
            scheduleAppleLyricsIdlePrefetch(recyclerView, APPLE_LYRICS_IDLE_PREFETCH_ANIMATOR_RETRY_MS)
        }
        return
    }
    blurState.withRuntimeState(recyclerView) { it.idlePrefetchAnimatorRetries = 0 }

    val adapter = appleRecyclerAdapter(recyclerView) ?: return
    if (!isAppleLyricsRecyclerAdapter(adapter)) return
    val itemCount = appleRecyclerAdapterItemCount(adapter)
    if (itemCount <= 0) return

    ensureAppleLyricsRecyclerViewCacheSize(recyclerView)
    val prefetchMethod = resolveAppleRecyclerGapWorkerPrefetchMethod(recyclerView.javaClass) ?: return

    var minVisible = Int.MAX_VALUE
    var maxVisible = -1
    for (index in 0 until container.childCount) {
        val child = container.getChildAt(index) ?: continue
        if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
        val pos = appleLyricsChildAdapterPosition(recyclerView, child)
        if (pos >= 0) {
            if (pos < minVisible) minVisible = pos
            if (pos > maxVisible) maxVisible = pos
        }
    }
    if (maxVisible < 0 || maxVisible + 1 >= itemCount) return

    val lyricsIdentity = appleLyricsAdapterLyricsIdentity(adapter)
    val endPos = minOf(maxVisible + APPLE_LYRICS_IDLE_PREFETCH_LOOKAHEAD, itemCount - 1)
    val keepMin = (minVisible - 8).coerceAtLeast(0)
    val keepMax = maxVisible + 8
    val candidates = blurState.withRuntimeState(recyclerView) { state ->
        if (state.prefetchedAdapterRef?.get() !== adapter ||
            state.prefetchedLyricsIdentity != lyricsIdentity ||
            state.prefetchedItemCount != itemCount
        ) {
            state.prefetchedAdapterRef = WeakReference(adapter)
            state.prefetchedLyricsIdentity = lyricsIdentity
            state.prefetchedItemCount = itemCount
            state.prefetchedPositions.clear()
        } else if (state.prefetchedPositions.size > APPLE_LYRICS_ITEM_VIEW_CACHE_SIZE) {
            val it = state.prefetchedPositions.iterator()
            while (it.hasNext()) {
                val p = it.next()
                if (p < keepMin || p > keepMax) it.remove()
            }
        }
        buildList(endPos - maxVisible) {
            for (pos in (maxVisible + 1)..endPos) {
                if (pos !in state.prefetchedPositions) add(pos)
            }
        }
    }
    if (candidates.isEmpty()) return

    for (index in candidates.indices) {
        val pos = candidates[index]
        val startNs = System.nanoTime()
        val succeeded = AppleMainThreadCost.section("lyrics_idle_prefetch") {
            runCatching {
                prefetchMethod.invoke(null, recyclerView, pos, Long.MAX_VALUE)
            }.isSuccess
        }
        val elapsedNs = System.nanoTime() - startNs
        if (!succeeded) return
        blurState.withRuntimeState(recyclerView) { state ->
            state.prefetchedPositions.add(pos)
        }
        if (elapsedNs >= APPLE_LYRICS_IDLE_PREFETCH_COLD_THRESHOLD_NS) {
            if (AppleProviderEnvironment.diagnosticsEnabled) {
                ProviderLogger.diagnostic(
                    "Apple Music 歌词空闲预绑: pos=$pos/$itemCount, " +
                        "elapsedMs=${"%.1f".format(elapsedNs / 1_000_000.0)}"
                )
            }
            if (index + 1 < candidates.size) {
                scheduleAppleLyricsIdlePrefetch(recyclerView, APPLE_LYRICS_IDLE_PREFETCH_STEP_DELAY_MS)
            }
            return
        }
    }
}


