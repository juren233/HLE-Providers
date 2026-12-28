/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.juren233.hle.providers.applemusic.xposed

import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalStack
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import java.lang.reflect.Executable
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * De-duplicates one hook-install family by method identity.
 *
 * The backing set stays a [ConcurrentHashMap.newKeySet]; callers receive only the
 * first-install decision and can no longer reach or clear the collection.
 */
internal class AppleLyricsMethodInstallDedup {
    private val methods = ConcurrentHashMap.newKeySet<Executable>()

    /** Returns true the first time [method] is registered. */
    fun markInstalled(method: Executable): Boolean = methods.add(method)
}

internal data class CachedApplePronunciationWordsDecision(
    val methodName: String,
    val songId: String?,
    val hideMandarin: Boolean,
    val overridePronunciation: Boolean,
    val onlineRevision: Long,
    val textCacheGeneration: Int,
    val originalSize: Int,
    val wordTrack: ApplePronunciationWordTrack,
    val mainTimingPronunciation: String?,
    val officialPronunciation: String?,
    val onlinePronunciation: String?,
)

internal data class CachedApplePronunciationLineTextDecision(
    val songId: String?,
    val overridePronunciation: Boolean,
    val onlineRevision: Long,
    val textCacheGeneration: Int,
    val simplifyEnabled: Boolean,
    val displayText: String,
)

/**
 * Owns the pronunciation language, per-lyric-object context, one-shot render plan and
 * render-scope state.
 *
 * Container kinds are preserved verbatim: concurrent song map, weak identity map,
 * identity-keyed synchronized map (with its 256-entry reset) and a nested thread-local
 * stack. No operation blocks or joins; every callback stays outside the monitors.
 */
internal class AppleLyricsPronunciationState {
    private val languagesBySongId = ConcurrentHashMap<String, List<String>>()
    private val contextByLyricObject = WeakIdentityMap<Any, ApplePronunciationContext>()
    private val wordsDecisionByAddress = ConcurrentHashMap<Long, CachedApplePronunciationWordsDecision>()
    private val wordsDecisionByLineFallback = WeakIdentityMap<Any, CachedApplePronunciationWordsDecision>()
    private val lineDisplayByAddress = ConcurrentHashMap<Long, CachedApplePronunciationLineTextDecision>()
    private val pendingRenderPlans = Collections.synchronizedMap(
        IdentityHashMap<Any, ApplePronunciationRenderPlan>()
    )
    private val wordRenderContexts = ThreadLocalStack<ApplePronunciationWordRenderContext>()

    fun wordsDecisionFor(line: Any, methodName: String): CachedApplePronunciationWordsDecision? {
        val addr = AppleNativeLyricTextCache.pointerAddress(line)
        if (addr != 0L) {
            val slot = if (methodName.contains("Background", ignoreCase = true)) 1 else 0
            return wordsDecisionByAddress[AppleNativeLyricTextCache.packKey(addr, slot)]
        }
        return wordsDecisionByLineFallback[line]
    }

    fun rememberWordsDecision(line: Any, decision: CachedApplePronunciationWordsDecision) {
        val addr = AppleNativeLyricTextCache.pointerAddress(line)
        if (addr != 0L) {
            val slot = if (decision.methodName.contains("Background", ignoreCase = true)) 1 else 0
            if (wordsDecisionByAddress.size >= MAX_LINE_DECISIONS) {
                wordsDecisionByAddress.clear()
            }
            wordsDecisionByAddress[AppleNativeLyricTextCache.packKey(addr, slot)] = decision
            return
        }
        wordsDecisionByLineFallback[line] = decision
    }

    fun lineDisplayFor(line: Any, slot: Int): CachedApplePronunciationLineTextDecision? {
        val addr = AppleNativeLyricTextCache.pointerAddress(line)
        if (addr == 0L) return null
        return lineDisplayByAddress[AppleNativeLyricTextCache.packKey(addr, slot)]
    }

    fun rememberLineDisplay(line: Any, slot: Int, decision: CachedApplePronunciationLineTextDecision) {
        val addr = AppleNativeLyricTextCache.pointerAddress(line)
        if (addr == 0L) return
        if (lineDisplayByAddress.size >= MAX_LINE_DECISIONS) {
            lineDisplayByAddress.clear()
        }
        lineDisplayByAddress[AppleNativeLyricTextCache.packKey(addr, slot)] = decision
    }

    fun clearLineDecisions() {
        wordsDecisionByAddress.clear()
        wordsDecisionByLineFallback.clear()
        lineDisplayByAddress.clear()
    }

    fun rememberLanguages(songId: String, languages: List<String>) {
        languagesBySongId[songId] = languages
    }

    fun languages(songId: String): List<String>? = languagesBySongId[songId]

    fun putContext(lyricObject: Any, context: ApplePronunciationContext) {
        contextByLyricObject[lyricObject] = context
    }

    fun contextFor(lyricObject: Any): ApplePronunciationContext? =
        contextByLyricObject[lyricObject]

    /** Registers a one-shot plan for [vector]; the caps and reset threshold are unchanged. */
    fun registerRenderPlan(vector: Any, plan: ApplePronunciationRenderPlan) {
        synchronized(pendingRenderPlans) {
            if (pendingRenderPlans.size >= MAX_RENDER_PLANS) {
                pendingRenderPlans.clear()
            }
            pendingRenderPlans[vector] = plan
        }
    }

    /** Consumes the plan registered for [vector], if any. */
    fun consumeRenderPlan(vector: Any): ApplePronunciationRenderPlan? =
        synchronized(pendingRenderPlans) {
            pendingRenderPlans.remove(vector)
        }

    fun clearRenderPlans() {
        synchronized(pendingRenderPlans) {
            pendingRenderPlans.clear()
        }
    }

    fun currentWordRenderContext(): ApplePronunciationWordRenderContext? =
        wordRenderContexts.current

    fun pushWordRenderContext(context: ApplePronunciationWordRenderContext) {
        wordRenderContexts.push(context)
    }

    fun popWordRenderContext() {
        wordRenderContexts.pop()
    }

    internal companion object {
        /** Kept equal to the pre-migration inline cap in registerApplePronunciationRenderPlan. */
        const val MAX_RENDER_PLANS = 256
        const val MAX_LINE_DECISIONS = 512
    }
}

/**
 * Owns the "已处理过该 View" identity sets used by the loading-overlay and translation-button
 * suppression paths. Identity semantics rely on View not overriding equals/hashCode.
 */
internal class AppleLyricsViewTracking {
    private val suppressedLoadingViews =
        Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val forcedTranslationButtons =
        Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    fun markLoadingViewSuppressedIfNew(view: Any): Boolean = suppressedLoadingViews.add(view)

    fun markTranslationButtonForcedIfNew(view: Any): Boolean = forcedTranslationButtons.add(view)
}

/**
 * Debug-only signature de-duplication for the three pronunciation diagnostic streams.
 * No production decision reads these sets; release builds must not add entries here.
 */
internal class AppleLyricsPronunciationDiagnostics {
    private val songSnapshotSignatures = ConcurrentHashMap.newKeySet<String>()
    private val runtimeKeys = ConcurrentHashMap.newKeySet<String>()
    private val bindingKeys = ConcurrentHashMap.newKeySet<String>()

    fun markSongSnapshotLogged(signature: String): Boolean = songSnapshotSignatures.add(signature)

    fun markRuntimeReported(songId: String, dedupeKey: String): Boolean =
        runtimeKeys.add("$songId|$dedupeKey")

    fun hasBindingReported(songId: String, dedupeKey: String): Boolean =
        bindingKeys.contains("$songId|$dedupeKey")

    fun markBindingReported(songId: String, dedupeKey: String): Boolean =
        bindingKeys.add("$songId|$dedupeKey")
}
