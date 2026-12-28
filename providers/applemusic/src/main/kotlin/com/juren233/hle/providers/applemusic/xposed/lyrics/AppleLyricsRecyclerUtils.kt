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
    val clazz = adapter.javaClass
    var method = activePositionsMethodCache[clazz]
    if (method == null) {
        if (clazz in missingActivePositionsClasses) return emptySet()
        val methodName = runCatching {
            lyricsAdapterMember(
                adapter,
                AppleMusicRuntimeMember.LYRICS_ADAPTER_ACTIVE_POSITIONS_METHOD,
            )
        }.getOrNull() ?: return emptySet()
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
            return emptySet()
        }
    }
    val raw = runCatching { method.invoke(adapter) as? Iterable<*> }.getOrNull() ?: return emptySet()
    val result = LinkedHashSet<Int>(4)
    for (item in raw) {
        val pos = (item as? Number)?.toInt() ?: continue
        if (pos >= 0) result.add(pos)
    }
    return if (result.isEmpty()) emptySet() else result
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

