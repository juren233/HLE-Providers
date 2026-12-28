/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.animation.Animator
import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurHooks
import com.juren233.hle.providers.applemusic.xposed.AppleMusicHookPoint
import com.juren233.hle.providers.applemusic.xposed.AppleMusicProviderRuntime
import com.juren233.hle.providers.applemusic.xposed.AppleMusicRuntimeMember
import com.juren233.hle.providers.applemusic.xposed.AppleProviderEnvironment
import com.juren233.hle.providers.applemusic.xposed.ProviderLogger
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalStack
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 修复 Apple Music 逐字歌词中 CJK 行末/句末进度在切句前突然冲刺填满的原生问题。
 *
 * Apple Music 7.1.0 (1635) 字节码核实的双根因：
 * 1. `kka.a0` 对 CJK（`CJK_UNIFIED_IDEOGRAPHS` / `HIRAGANA` / `KATAKANA`）一律返回 `0.0f`，
 *    导致每行/折行最后一个 CJK 字漏加 `30dp` 羽化行程；随后 `kka.b0` 追加了一个延迟
 *    `word.duration` 启动、时长 `500ms` 且目标写死成整行容器右端 `1.0f + feather` 的
 *    `KARAOKE_SPLIT_ON_CHARS_LANGUAGES_RUSH_GRADIENT_TAG` 动画，短句扫过尾字仅 ~70ms；
 * 2. `PlayerLyricsViewFragment` 通过 `suggestLineOffset(-480..-750)` 提前切句，触发 `kka.k`
 *    取消正在运行的词动画 `eVar.o` 并经 `xja/fka` 启动 `250ms` 冲刺到 `1.0f + feather` 的补完动画，
 *    将尚未唱完的尾字在几十毫秒内瞬间填满。
 *
 * 本类归属「补全 CJK 歌词高光」开关：
 * - 为 CJK 行末/折行末字补回与英文一致的 `+1.0 × featherWidth` 羽化行程；
 * - 移除 `kka.b0` 返回的 `KARAOKE_SPLIT_ON_CHARS_LANGUAGES_RUSH_GRADIENT_TAG` 冲刺动画；
 * - 提前切句时接管 `xja/fka` 的 250ms 冲刺，按原生词时间轴剩余时长平滑推进到真实文字末端 + 羽化宽，
 *   并在 `kka$o` 变暗淡出期间保留已淡暗的颜色数组，避免推进与淡出冲突闪烁。
 */
internal class AppleLyricsCjkKaraokeFillHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val isEnabled: () -> Boolean,
    private val isPlaying: () -> Boolean,
    private val smoothPlaybackPositionMs: () -> Double,
    private val activeAdapterPositions: (Any) -> Set<Int>,
    private val cachedLinePlan: (ViewGroup) -> AppleLyricsCjkHighlightEngine.LineHighlightPlan?,
) {
    private class TrackedCjkMask(
        val flexboxRef: WeakReference<ViewGroup>,
        var isRtl: Boolean,
        var isBackground: Boolean,
        var featherFraction: Float,
        var lastWordStartUptimeMs: Long,
        var lastWordDurationMs: Int,
        var lastWordIsLineEnd: Boolean,
        var lastWordStartFraction: Float,
    )

    private class DeactivationSnapshot(
        val mask: Any,
        val flexbox: ViewGroup,
        val beforeFraction: Float,
        val tracked: TrackedCjkMask,
    )

    private class BindDeactivationScope(
        val snapshotsByMask: IdentityHashMap<Any, DeactivationSnapshot>,
        val nowUptimeMs: Long,
        val xjaInterceptedMasks: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap()),
        val resetSeenMasks: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap()),
    )

    private class PendingXjaIntercept(
        val snapshot: DeactivationSnapshot,
        val armedAtUptimeMs: Long,
    )

    internal data class Keyframe(
        val elapsedMs: Float,
        val fraction: Float,
    )

    internal sealed class TakeoverCurve {
        data object Hold : TakeoverCurve()
        data class Piecewise(val keyframes: List<Keyframe>) : TakeoverCurve() {
            val totalDurationMs: Float
                get() = keyframes.lastOrNull()?.elapsedMs ?: 0f
            val endFraction: Float
                get() = keyframes.lastOrNull()?.fraction ?: 0f
        }
    }

    internal data class FlexSlotTiming(
        val beginMs: Float,
        val endMs: Float,
        val restLeft: Float,
        val restRight: Float,
    )

    private class ActiveMaskTakeover(
        val maskRef: WeakReference<Any>,
        val flexboxRef: WeakReference<ViewGroup>,
        val isRtl: Boolean,
        val featherFraction: Float,
        val startUptimeMs: Long,
        val suppressUntilUptimeMs: Long,
        val curve: TakeoverCurve,
        var accumulatedActiveMs: Float = 0f,
        var lastTickUptimeMs: Long = startUptimeMs,
        var wasPlaying: Boolean = true,
        var currentFraction: Float,
        var sweepFinished: Boolean = curve is TakeoverCurve.Hold,
        var restingFractionRestored: Boolean = false,
    )

    private val trackedCjkMasks = WeakIdentityMap<Any, TrackedCjkMask>()
    private val activeTakeovers = WeakIdentityMap<Any, ActiveMaskTakeover>()
    private val activeTakeoverRefs = ArrayList<ActiveMaskTakeover>(4)
    private val pendingDeactivationMasks = WeakIdentityMap<Any, PendingXjaIntercept>()
    private val bindScopes = ThreadLocalStack<BindDeactivationScope>()

    private class FieldBox(val field: Field?)

    private val wordPropsTextFieldCache = ConcurrentHashMap<Class<*>, FieldBox>()
    private val bindingRootViewFieldCache = ConcurrentHashMap<Class<*>, FieldBox>()
    private val holderItemViewFieldCache = ConcurrentHashMap<Class<*>, FieldBox>()
    private val adapterLineIdMethodCache = ConcurrentHashMap<Class<*>, Method>()
    private val adapterDeactivatingMethodCache = ConcurrentHashMap<Class<*>, Method>()
    private val animatorGetTagMethodCache = ConcurrentHashMap<Class<*>, Method>()
    private val animatorNoTagClasses = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

    private val featherHookHitLogged = AtomicBoolean(false)
    private val rushRemovedHitLogged = AtomicBoolean(false)
    private val takeoverHitLogged = AtomicBoolean(false)

    private var maskClass: Class<*>? = null
    private var layoutClass: Class<*>? = null
    private var maskUpdateMethod: Method? = null
    private var startChildField: Field? = null
    private var endChildField: Field? = null
    private var rectField: Field? = null
    private var colorsField: Field? = null
    private var fractionField: Field? = null
    private var getAllMasksMethod: Method? = null
    private var cachedFeatherDimenId: Int = UNRESOLVED_RES_ID

    private var insideOwnMaskUpdate: Boolean = false
    private var frameLoopScheduled: Boolean = false
    private val frameCallback = Choreographer.FrameCallback {
        frameLoopScheduled = false
        onTakeoverChoreographerFrame()
    }

    fun installHooks(
        installed: MutableList<String>,
        failed: MutableList<String>,
    ) {
        val resolvedMask = runCatching {
            runtime.hookResolver.resolveMethod(AppleMusicHookPoint.LYRICS_GRADIENT_MASK_UPDATE)
        }.onFailure { throwable ->
            failed += "CjkKaraokeFill.MaskUpdate:${throwable.javaClass.simpleName}"
        }.getOrNull() ?: return

        val mMethod = resolvedMask.method.apply { isAccessible = true }
        val mClass = mMethod.declaringClass
        val mTarget = resolvedMask.target
        val lClass = runCatching {
            runtime.classLoader.loadClass(
                mTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_GRADIENT_LAYOUT_CLASS_NAME),
            )
        }.onFailure { throwable ->
            failed += "CjkKaraokeFill.GradientLayout:${throwable.javaClass.simpleName}"
        }.getOrNull() ?: return

        val scField = runCatching {
            mClass.getDeclaredField(
                mTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_START_CHILD_FIELD),
            ).apply { isAccessible = true }
        }.getOrNull()
        val ecField = runCatching {
            mClass.getDeclaredField(
                mTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_END_CHILD_FIELD),
            ).apply { isAccessible = true }
        }.getOrNull()
        val rField = runCatching {
            mClass.getDeclaredField(
                mTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_RECT_FIELD),
            ).apply { isAccessible = true }
        }.getOrNull()
        val cField = runCatching {
            mClass.getDeclaredField(
                mTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_COLORS_FIELD),
            ).apply { isAccessible = true }
        }.getOrNull()
        val fField = runCatching {
            mClass.getDeclaredField(
                mTarget.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_FRACTION_FIELD),
            ).apply { isAccessible = true }
        }.getOrNull()
        val allMasksMethod = runCatching {
            lClass.getMethod("getAllMasks").apply { isAccessible = true }
        }.getOrNull()

        if (scField == null || ecField == null || cField == null || fField == null || allMasksMethod == null) {
            failed += "CjkKaraokeFill.MaskMembersUnavailable"
            return
        }

        maskClass = mClass
        layoutClass = lClass
        maskUpdateMethod = mMethod
        startChildField = scField
        endChildField = ecField
        rectField = rField
        colorsField = cField
        fractionField = fField
        getAllMasksMethod = allMasksMethod

        val adapterClasses = runCatching {
            runtime.hookResolver.resolveClasses(AppleMusicHookPoint.LYRICS_WORD_RENDER_ADAPTER)
        }.onFailure { throwable ->
            failed += "CjkKaraokeFill.WordRenderAdapter:${throwable.javaClass.simpleName}"
        }.getOrDefault(emptyList())

        if (adapterClasses.isEmpty()) {
            failed += "CjkKaraokeFill.WordRenderAdapterEmpty"
            return
        }

        var installedAnyAdapterHook = false
        for (resolvedAdapter in adapterClasses) {
            val adapterClass = resolvedAdapter.clazz
            val methods = adapterClass.declaredMethods
            methods.singleOrNull(::isAdapterPosToLineIdMethod)?.let { m ->
                m.isAccessible = true
                adapterLineIdMethodCache[adapterClass] = m
            }
            methods.singleOrNull(::isLineDeactivatingMethod)?.let { m ->
                m.isAccessible = true
                adapterDeactivatingMethodCache[adapterClass] = m
            }

            val featherMethod = methods.firstOrNull { method ->
                isFeatherLookaheadMethod(method, mClass)
            }
            if (featherMethod != null) {
                runCatching {
                    featherMethod.isAccessible = true
                    runtime.hookRegistrar.installResultOverrideHook(featherMethod) { call, originalResult ->
                        onFeatherLookaheadResult(call.args, originalResult)
                    }
                    installed += "CjkKaraokeFill.${adapterClass.simpleName}#${featherMethod.name}[feather]"
                    installedAnyAdapterHook = true
                }.onFailure { throwable ->
                    failed += "CjkKaraokeFill.feather:${throwable.javaClass.simpleName}"
                }
            } else {
                failed += "CjkKaraokeFill.${adapterClass.simpleName}.featherNotFound"
            }

            val gradientAnimMethod = methods.firstOrNull { method ->
                isGradientAnimatorBuilderMethod(method, mClass, lClass)
            }
            if (gradientAnimMethod != null) {
                runCatching {
                    gradientAnimMethod.isAccessible = true
                    runtime.hookRegistrar.installHook(
                        executable = gradientAnimMethod,
                        after = { call, result ->
                            onGradientAnimatorsBuilt(call.args, result)
                        },
                    )
                    installed += "CjkKaraokeFill.${adapterClass.simpleName}#${gradientAnimMethod.name}[animators]"
                    installedAnyAdapterHook = true
                }.onFailure { throwable ->
                    failed += "CjkKaraokeFill.animators:${throwable.javaClass.simpleName}"
                }
            } else {
                failed += "CjkKaraokeFill.${adapterClass.simpleName}.animatorsNotFound"
            }

            val bindMethod = methods.firstOrNull(::isOnBindViewHolderMethod)
            if (bindMethod != null) {
                runCatching {
                    bindMethod.isAccessible = true
                    runtime.hookRegistrar.installHook(
                        executable = bindMethod,
                        before = { call ->
                            onAdapterBindBefore(call.thisObject, call.args)
                        },
                        after = { _, _ ->
                            onAdapterBindAfter()
                        },
                    )
                    installed += "CjkKaraokeFill.${adapterClass.simpleName}#${bindMethod.name}[bind]"
                }.onFailure { throwable ->
                    failed += "CjkKaraokeFill.bind:${throwable.javaClass.simpleName}"
                }
            } else {
                failed += "CjkKaraokeFill.${adapterClass.simpleName}.bindNotFound"
            }
        }

        if (installedAnyAdapterHook) {
            runCatching {
                runtime.hookRegistrar.installConditionalVoidSkipHook(mMethod) { call ->
                    shouldSkipExternalMaskUpdate(call.thisObject, call.args)
                }
                installed += "CjkKaraokeFill.${mClass.simpleName}#${mMethod.name}[mask-guard]"
            }.onFailure { throwable ->
                failed += "CjkKaraokeFill.maskGuard:${throwable.javaClass.simpleName}"
            }
        }
    }

    fun reset() {
        cancelFrameLoop()
        activeTakeovers.clear()
        activeTakeoverRefs.clear()
        pendingDeactivationMasks.clear()
        trackedCjkMasks.clear()
    }

    private fun onFeatherLookaheadResult(args: List<Any?>, originalResult: Any?): Any? {
        if (!isEnabled()) return originalResult
        val origFloat = (originalResult as? Number)?.toFloat() ?: return originalResult
        val isNarrowRuby = args.getOrNull(5) as? Boolean ?: false
        val wordProps = args.getOrNull(3) ?: return originalResult
        val binding = args.getOrNull(4) ?: return originalResult
        val wordText = readWordPropsText(wordProps)
        // 当同词多字被合并进同一个 lyrics_pronunciation_vertical_group 的顶排水平容器后，
        // 词内非末字虽满足 width < verticalGroup.width（isNarrowRuby=true），但其右侧紧邻同词下一字、
        // 并非空白留白；若放行 +0.5×feather 会提前 15dp 溢光到下一字，此处归零与常规紧邻 CJK 字保持一致。
        if (isNarrowRuby && origFloat > 0f && isAppleCjkSplitText(wordText)) {
            val wordView = readBindingRootView(binding)
            if (wordView != null && isNonLastChildInHorizontalGroup(wordView)) {
                return 0f
            }
        }
        if (origFloat > 0f) return originalResult
        val featherFraction = (args.getOrNull(0) as? Number)?.toFloat() ?: return originalResult
        if (!featherFraction.isFinite() || featherFraction <= 0f) return originalResult
        if (isNarrowRuby) return originalResult

        val flexbox = args.getOrNull(1) as? ViewGroup ?: return originalResult
        val mask = args.getOrNull(2) ?: return originalResult

        if (!isAppleCjkSplitText(wordText)) return originalResult

        val endChild = readIntField(endChildField, mask)
        val wordView = readBindingRootView(binding) ?: return originalResult
        if (!isLastWordInFlexLine(flexbox, endChild, wordView)) return originalResult

        if (AppleProviderEnvironment.diagnosticsEnabled &&
            featherHookHitLogged.compareAndSet(false, true)
        ) {
            ProviderLogger.diagnostic(
                "Apple Music CJK 句末羽化补全首次命中: word=${wordText?.take(8)}, " +
                    "endChild=$endChild, feather=${"%.4f".format(featherFraction)}",
            )
        }
        return featherFraction
    }

    private fun onGradientAnimatorsBuilt(args: List<Any?>, result: Any?) {
        if (!isEnabled()) return
        val animators = result as? MutableList<*> ?: return
        var removedRush = false
        val iterator = animators.iterator()
        while (iterator.hasNext()) {
            val anim = iterator.next() as? Animator ?: continue
            if (isRushGradientAnimator(anim)) {
                iterator.remove()
                removedRush = true
            }
        }
        if (removedRush &&
            AppleProviderEnvironment.diagnosticsEnabled &&
            rushRemovedHitLogged.compareAndSet(false, true)
        ) {
            ProviderLogger.diagnostic(
                "Apple Music CJK 句末 RUSH_GRADIENT 冲刺动画移除首次命中",
            )
        }

        val isCjkSplit = args.getOrNull(5) as? Boolean ?: false
        val wordProps = args.getOrNull(2)
        if (!isCjkSplit && (wordProps == null || !isAppleCjkSplitText(readWordPropsText(wordProps)))) {
            return
        }

        val maskKey = (args.getOrNull(0) as? Number)?.toInt() ?: return
        val masks = args.getOrNull(1) as? Array<*> ?: return
        val flexbox = args.getOrNull(4) as? ViewGroup ?: return
        val isRtl = args.getOrNull(6) as? Boolean ?: false
        val isBg = args.getOrNull(7) as? Boolean ?: false
        val durationMs = (args.getOrNull(8) as? Number)?.toInt() ?: 0
        val bindings = args.getOrNull(3) as? List<*> ?: emptyList<Any?>()
        val lastBindingRoot = bindings.lastOrNull()?.let(::readBindingRootView)

        val targetMask = findMaskByStartChild(masks, maskKey) ?: return
        val endChild = readIntField(endChildField, targetMask)
        val isLineEnd = lastBindingRoot != null && isLastWordInFlexLine(flexbox, endChild, lastBindingRoot)
        val featherFraction = resolveFeatherFraction(flexbox)
        if (!featherFraction.isFinite() || featherFraction <= 0f) return

        val nowUptime = SystemClock.uptimeMillis()
        val currentMaskFraction = readFloatField(fractionField, targetMask)

        val existing = trackedCjkMasks[targetMask]
        if (existing != null && existing.flexboxRef.get() === flexbox) {
            existing.isRtl = isRtl
            existing.isBackground = isBg
            existing.featherFraction = featherFraction
            existing.lastWordStartUptimeMs = nowUptime
            existing.lastWordDurationMs = durationMs
            existing.lastWordIsLineEnd = isLineEnd
            existing.lastWordStartFraction = currentMaskFraction
        } else {
            trackedCjkMasks[targetMask] = TrackedCjkMask(
                flexboxRef = WeakReference(flexbox),
                isRtl = isRtl,
                isBackground = isBg,
                featherFraction = featherFraction,
                lastWordStartUptimeMs = nowUptime,
                lastWordDurationMs = durationMs,
                lastWordIsLineEnd = isLineEnd,
                lastWordStartFraction = currentMaskFraction,
            )
        }

        // 正在重新接收新词进度，清理该遮罩上任何残留退场接管状态。
        removeTakeoverForMask(targetMask)
        pendingDeactivationMasks.remove(targetMask)
    }

    private fun onAdapterBindBefore(adapter: Any?, args: List<Any?>) {
        if (!isEnabled() || adapter == null) return
        val holder = args.getOrNull(0) ?: return
        val position = (args.getOrNull(1) as? Number)?.toInt() ?: return
        val adapterClass = adapter.javaClass
        val lineId = adapterLineIdMethodCache[adapterClass]?.let { method ->
            runCatching { (method.invoke(adapter, position, true) as? Number)?.toInt() }.getOrNull()
        } ?: position
        val deactivating = adapterDeactivatingMethodCache[adapterClass]?.let { method ->
            runCatching { method.invoke(adapter, lineId) as? Boolean }.getOrNull()
        } ?: (lineId !in runCatching { activeAdapterPositions(adapter) }.getOrDefault(emptySet()))
        if (!deactivating) return

        val itemView = readHolderItemView(holder) as? ViewGroup ?: return
        val lClass = layoutClass ?: return
        val allMasksMethod = getAllMasksMethod ?: return
        val nowUptime = SystemClock.uptimeMillis()

        val snapshots = IdentityHashMap<Any, DeactivationSnapshot>()
        collectFlexboxes(itemView, lClass) { flexbox ->
            val rawMasks = runCatching { allMasksMethod.invoke(flexbox) as? List<*> }.getOrNull()
                ?: return@collectFlexboxes
            for (i in rawMasks.indices) {
                val mask = rawMasks[i] ?: continue
                val tracked = trackedCjkMasks[mask] ?: continue
                if (tracked.flexboxRef.get() !== flexbox) continue
                if (nowUptime - tracked.lastWordStartUptimeMs > RECENT_ACTIVE_WINDOW_MS) continue
                val beforeFraction = readFloatField(fractionField, mask)
                if (!isFractionInProgress(beforeFraction, tracked.featherFraction, tracked.isRtl)) continue
                snapshots[mask] = DeactivationSnapshot(
                    mask = mask,
                    flexbox = flexbox,
                    beforeFraction = beforeFraction,
                    tracked = tracked,
                )
            }
        }
        if (snapshots.isNotEmpty()) {
            bindScopes.push(BindDeactivationScope(snapshotsByMask = snapshots, nowUptimeMs = nowUptime))
        }
    }

    private fun onAdapterBindAfter() {
        val scope = bindScopes.pop() ?: return
        for ((mask, snapshot) in scope.snapshotsByMask) {
            if (mask in scope.resetSeenMasks) {
                removeTakeoverForMask(mask)
                pendingDeactivationMasks.remove(mask)
                continue
            }
            if (mask in scope.xjaInterceptedMasks) {
                continue
            }
            // 部分机型可能将 ValueAnimator.start() 首帧回调延至下个 Choreographer 帧，兜底挂短窗监听。
            pendingDeactivationMasks[mask] = PendingXjaIntercept(
                snapshot = snapshot,
                armedAtUptimeMs = scope.nowUptimeMs,
            )
        }
    }

    private fun shouldSkipExternalMaskUpdate(mask: Any?, args: List<Any?>): Boolean {
        if (insideOwnMaskUpdate || mask == null || !isEnabled()) return false
        val positions = args.getOrNull(1) as? FloatArray
        val fraction = (args.getOrNull(2) as? Number)?.toFloat()

        val scope = bindScopes.current
        if (positions == null) {
            // 全行复位/跳播/系统动画关闭：立即解除接管，完整放行原生复位。
            scope?.resetSeenMasks?.add(mask)
            removeTakeoverForMask(mask)
            pendingDeactivationMasks.remove(mask)
            return false
        }
        if (fraction == null) {
            // kka$o / nka 淡暗颜色动画（fraction == null）：必须放行更新 mask.g 颜色，不改动渐变位置。
            return false
        }

        val nowUptime = SystemClock.uptimeMillis()

        // 1) kka.k -> xja 同步首帧（start() 立即触发 fka，fraction == beforeFraction）。
        val bindSnapshot = scope?.snapshotsByMask?.get(mask)
        if (bindSnapshot != null &&
            abs(fraction - bindSnapshot.beforeFraction) <= XJA_FIRST_TICK_EPSILON
        ) {
            scope.xjaInterceptedMasks.add(mask)
            startOutgoingTakeover(bindSnapshot, nowUptime)
            return true
        }

        // 2) 已处于平滑退场接管期的遮罩：在冲刺动画周期结束前拦截外部 fka 250ms 冲刺写入。
        val existing = activeTakeovers[mask]
        if (existing != null) {
            if (!existing.sweepFinished || nowUptime < existing.suppressUntilUptimeMs) {
                return true
            }
            removeTakeoverForMask(mask)
            return false
        }

        // 3) 兜底拦截延迟一帧启动的 xja/fka 动画。
        val pending = pendingDeactivationMasks[mask]
        if (pending != null) {
            pendingDeactivationMasks.remove(mask)
            if (nowUptime - pending.armedAtUptimeMs <= PENDING_XJA_WINDOW_MS &&
                isFractionMovingForwardOrEqual(
                    candidate = fraction,
                    baseline = pending.snapshot.beforeFraction,
                    isRtl = pending.snapshot.tracked.isRtl,
                )
            ) {
                startOutgoingTakeover(pending.snapshot, nowUptime)
                return true
            }
        }

        return false
    }

    private fun startOutgoingTakeover(snapshot: DeactivationSnapshot, nowUptimeMs: Long) {
        val mask = snapshot.mask
        val flexbox = snapshot.flexbox
        val tracked = snapshot.tracked
        val startChild = readIntField(startChildField, mask)
        val endChild = readIntField(endChildField, mask)
        val fMax = maxOf(flexbox.width, flexbox.measuredWidth).toFloat()
        if (fMax <= 0f) return

        val textEndFraction = computeFlexLineTextEndFraction(
            flexbox = flexbox,
            startChild = startChild,
            endChild = endChild,
            featherFraction = tracked.featherFraction,
            isRtl = tracked.isRtl,
        ) ?: return

        val maskRect = runCatching { rectField?.get(mask) as? Rect }.getOrNull()
        val flexSlots = if (!tracked.isBackground) {
            extractFlexLineSlotTimings(cachedLinePlan(flexbox), maskRect, tracked.isRtl)
        } else {
            emptyList()
        }
        val playbackPosMs = smoothPlaybackPositionMs()
        val nowWordTimeMs = if (playbackPosMs.isFinite() && playbackPosMs >= 0.0) {
            playbackPosMs.toFloat() + APPLE_WORD_OFFSET_MS
        } else {
            Float.NaN
        }

        val curve = buildTakeoverCurve(
            startFraction = snapshot.beforeFraction,
            textEndFraction = textEndFraction,
            featherFraction = tracked.featherFraction,
            isRtl = tracked.isRtl,
            fMax = fMax,
            nowUptimeMs = nowUptimeMs,
            lastWordStartUptimeMs = tracked.lastWordStartUptimeMs,
            lastWordDurationMs = tracked.lastWordDurationMs,
            lastWordIsLineEnd = tracked.lastWordIsLineEnd,
            lastWordStartFraction = tracked.lastWordStartFraction,
            flexSlots = flexSlots,
            nowWordTimeMs = nowWordTimeMs,
        )

        val takeover = ActiveMaskTakeover(
            maskRef = WeakReference(mask),
            flexboxRef = WeakReference(flexbox),
            isRtl = tracked.isRtl,
            featherFraction = tracked.featherFraction,
            startUptimeMs = nowUptimeMs,
            suppressUntilUptimeMs = nowUptimeMs + XJA_SUPPRESS_DURATION_MS,
            curve = curve,
            currentFraction = snapshot.beforeFraction,
        )
        removeTakeoverForMask(mask)
        activeTakeovers[mask] = takeover
        activeTakeoverRefs.add(takeover)

        if (AppleProviderEnvironment.diagnosticsEnabled &&
            takeoverHitLogged.compareAndSet(false, true)
        ) {
            val durLabel = when (curve) {
                TakeoverCurve.Hold -> "hold"
                is TakeoverCurve.Piecewise -> "${curve.totalDurationMs.toInt()}ms(kf=${curve.keyframes.size})"
            }
            ProviderLogger.diagnostic(
                "Apple Music CJK 切句尾段平滑接管首次命中: start=${"%.3f".format(snapshot.beforeFraction)}, " +
                    "target=${"%.3f".format(textEndFraction)}, lineEnd=${tracked.lastWordIsLineEnd}, curve=$durLabel",
            )
        }

        scheduleNextFrame()
    }

    private fun onTakeoverChoreographerFrame() {
        if (!isEnabled() || activeTakeoverRefs.isEmpty()) {
            if (!isEnabled()) reset()
            return
        }
        val nowUptime = SystemClock.uptimeMillis()
        val playing = isPlaying()

        var i = activeTakeoverRefs.size - 1
        while (i >= 0) {
            val takeover = activeTakeoverRefs[i]
            val mask = takeover.maskRef.get()
            val flexbox = takeover.flexboxRef.get()
            if (mask == null || flexbox == null || !flexbox.isAttachedToWindow) {
                if (mask != null) activeTakeovers.remove(mask)
                activeTakeoverRefs.removeAt(i)
                i--
                continue
            }

            if (activeTakeovers[mask] !== takeover) {
                activeTakeoverRefs.removeAt(i)
                i--
                continue
            }

            val maxDt = if (takeover.wasPlaying && playing) MAX_CONTINUOUS_FRAME_DT_MS else MAX_FRAME_DT_MS
            val dtMs = (nowUptime - takeover.lastTickUptimeMs).coerceIn(0L, maxDt)
            takeover.lastTickUptimeMs = nowUptime
            takeover.wasPlaying = playing
            if (playing && !takeover.sweepFinished) {
                takeover.accumulatedActiveMs += dtMs.toFloat()
            }

            when (val curve = takeover.curve) {
                TakeoverCurve.Hold -> {
                    takeover.sweepFinished = true
                }
                is TakeoverCurve.Piecewise -> {
                    if (!takeover.sweepFinished) {
                        val nextFraction = evaluateTakeoverCurve(curve, takeover.accumulatedActiveMs)
                        val done = takeover.accumulatedActiveMs >= curve.totalDurationMs - 0.5f
                        takeover.currentFraction = nextFraction
                        applyTakeoverFraction(mask, nextFraction, takeover.featherFraction, takeover.isRtl)
                        if (done) {
                            takeover.sweepFinished = true
                        }
                    }
                }
            }

            val suppressionElapsed = nowUptime >= takeover.suppressUntilUptimeMs
            if (takeover.sweepFinished && suppressionElapsed) {
                if (!takeover.restingFractionRestored) {
                    takeover.restingFractionRestored = true
                    restoreRestingMaskFraction(mask, takeover.isRtl)
                }
                activeTakeovers.remove(mask)
                activeTakeoverRefs.removeAt(i)
            }
            i--
        }

        if (activeTakeoverRefs.isNotEmpty()) {
            scheduleNextFrame()
        }
    }

    private fun applyTakeoverFraction(
        mask: Any,
        fraction: Float,
        featherFraction: Float,
        isRtl: Boolean,
    ) {
        val updateMethod = maskUpdateMethod ?: return
        val currentColors = runCatching { colorsField?.get(mask) as? IntArray }.getOrNull() ?: return
        if (currentColors.size < 2) return
        val positions = computeGradientPositions(fraction, featherFraction, isRtl)
        insideOwnMaskUpdate = true
        try {
            updateMethod.invoke(mask, currentColors, positions, fraction)
        } catch (_: Throwable) {
            // 忽略宿主销毁期的偶发反射异常
        } finally {
            insideOwnMaskUpdate = false
        }
    }

    private fun restoreRestingMaskFraction(mask: Any, isRtl: Boolean) {
        runCatching {
            fractionField?.setFloat(mask, if (isRtl) 1f else 0f)
        }
    }

    private fun removeTakeoverForMask(mask: Any) {
        val removed = activeTakeovers[mask] ?: return
        activeTakeovers.remove(mask)
        for (i in activeTakeoverRefs.size - 1 downTo 0) {
            if (activeTakeoverRefs[i] === removed) {
                activeTakeoverRefs.removeAt(i)
            }
        }
    }

    private fun scheduleNextFrame() {
        if (frameLoopScheduled) return
        frameLoopScheduled = true
        runCatching { Choreographer.getInstance().postFrameCallback(frameCallback) }
            .onFailure { frameLoopScheduled = false }
    }

    private fun cancelFrameLoop() {
        if (!frameLoopScheduled) return
        frameLoopScheduled = false
        runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
    }

    private fun findMaskByStartChild(masks: Array<*>, maskKey: Int): Any? {
        val field = startChildField ?: return null
        for (i in masks.indices) {
            val mask = masks[i] ?: continue
            if (readIntField(field, mask) == maskKey) return mask
        }
        return null
    }

    private fun resolveFeatherFraction(flexbox: ViewGroup): Float {
        val width = maxOf(flexbox.width, flexbox.measuredWidth)
        if (width <= 0) return 0f
        if (cachedFeatherDimenId == UNRESOLVED_RES_ID) {
            cachedFeatherDimenId = runCatching {
                flexbox.resources.getIdentifier(
                    FEATHER_WIDTH_DIMEN_NAME,
                    "dimen",
                    AppleLyricsBlurHooks.APPLE_MUSIC_PACKAGE,
                )
            }.getOrDefault(0)
        }
        val featherPx = if (cachedFeatherDimenId != 0) {
            runCatching { flexbox.resources.getDimension(cachedFeatherDimenId) }.getOrNull()
        } else {
            null
        } ?: (DEFAULT_FEATHER_WIDTH_DP * flexbox.resources.displayMetrics.density)
        return featherPx / width.toFloat()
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

    private fun readHolderItemView(holder: Any): View? {
        val clazz = holder.javaClass
        val field = holderItemViewFieldCache.getOrPut(clazz) {
            FieldBox(
                generateSequence<Class<*>>(clazz) { it.superclass }
                    .firstOrNull { it.name.startsWith(RECYCLER_VIEW_HOLDER_CLASS_PREFIX) }
                    ?.declaredFields
                    ?.firstOrNull { f -> !Modifier.isStatic(f.modifiers) && f.type == View::class.java }
                    ?.apply { isAccessible = true },
            )
        }.field ?: return null
        return runCatching { field.get(holder) as? View }.getOrNull()
    }

    private fun isRushGradientAnimator(animator: Animator): Boolean {
        val clazz = animator.javaClass
        if (clazz !in animatorNoTagClasses) {
            val method = animatorGetTagMethodCache[clazz] ?: run {
                val found = runCatching {
                    clazz.getMethod("getTag").takeIf { it.parameterCount == 0 }?.apply { isAccessible = true }
                }.getOrNull()
                if (found != null) {
                    animatorGetTagMethodCache[clazz] = found
                    found
                } else {
                    animatorNoTagClasses.add(clazz)
                    null
                }
            }
            if (method != null) {
                val tag = runCatching { method.invoke(animator) }.getOrNull()
                return tag == RUSH_GRADIENT_TAG
            }
        }
        return animator is ValueAnimator &&
            clazz != ValueAnimator::class.java &&
            animator.duration == RUSH_GRADIENT_DURATION_MS &&
            animator.startDelay > 0L
    }

    private fun collectFlexboxes(
        root: ViewGroup,
        targetClass: Class<*>,
        onFound: (ViewGroup) -> Unit,
    ) {
        if (targetClass.isInstance(root)) {
            onFound(root)
            return
        }
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) as? ViewGroup ?: continue
            collectFlexboxes(child, targetClass, onFound)
        }
    }

    private fun isNonLastChildInHorizontalGroup(wordView: View): Boolean {
        val parent = wordView.parent as? LinearLayout ?: return false
        if (parent.orientation != LinearLayout.HORIZONTAL) return false
        val count = parent.childCount
        return count > 1 && parent.getChildAt(count - 1) !== wordView
    }

    private fun readIntField(field: Field?, target: Any): Int =
        if (field == null) -1 else runCatching { field.getInt(target) }.getOrDefault(-1)

    private fun readFloatField(field: Field?, target: Any): Float =
        if (field == null) 0f else runCatching { field.getFloat(target) }.getOrDefault(0f)

    internal companion object {
        const val RUSH_GRADIENT_TAG = "KARAOKE_SPLIT_ON_CHARS_LANGUAGES_RUSH_GRADIENT_TAG"
        private const val FEATHER_WIDTH_DIMEN_NAME = "lyrics_karaoke_gradient_feather_width"
        private const val DEFAULT_FEATHER_WIDTH_DP = 30f
        private const val FLEXBOX_CLASS_NAME = "com.google.android.flexbox.FlexboxLayout"
        private const val VIEW_DATA_BINDING_CLASS_NAME = "androidx.databinding.ViewDataBinding"
        private const val WORD_PROPS_CLASS_PREFIX =
            "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel\$"
        private const val RECYCLER_VIEW_HOLDER_CLASS_PREFIX =
            "androidx.recyclerview.widget.RecyclerView\$"
        private const val UNRESOLVED_RES_ID = -1

        /** Apple Music 逐词偏移（`PlayerLyricsViewFragment.java:972` `suggestWordOffset(-100)`）。 */
        const val APPLE_WORD_OFFSET_MS = 100f

        /** 兜底拦截 `xja` 250ms 冲刺动画的覆盖保护时长（略大于原生 250ms，避免尾部回跳）。 */
        const val XJA_SUPPRESS_DURATION_MS = 320L
        const val PENDING_XJA_WINDOW_MS = 48L
        const val RECENT_ACTIVE_WINDOW_MS = 10_000L
        const val XJA_FIRST_TICK_EPSILON = 0.02f
        const val END_REACHED_EPSILON = 0.002f
        const val MIN_REMAINING_MS = 32L
        const val MAX_REMAINING_MS = 4_000L
        const val MAX_FRAME_DT_MS = 48L
        const val MAX_CONTINUOUS_FRAME_DT_MS = 400L
        const val RUSH_GRADIENT_DURATION_MS = 500L

        /**
         * 与 Apple Music `kka.j0` 保持完全一致的字符块判定集合：
         * `CJK_UNIFIED_IDEOGRAPHS`、`HIRAGANA`、`KATAKANA`。
         */
        private val APPLE_CJK_SPLIT_BLOCKS: Set<Character.UnicodeBlock> = setOf(
            Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS,
            Character.UnicodeBlock.HIRAGANA,
            Character.UnicodeBlock.KATAKANA,
        )

        internal fun isAppleCjkSplitText(text: CharSequence?): Boolean {
            if (text.isNullOrEmpty()) return false
            val trimmed = text.trim()
            for (i in 0 until trimmed.length) {
                val block = Character.UnicodeBlock.of(trimmed[i])
                if (block != null && block in APPLE_CJK_SPLIT_BLOCKS) return true
            }
            return false
        }

        internal fun isFeatherLookaheadMethod(method: Method, maskClass: Class<*>): Boolean {
            if (!Modifier.isStatic(method.modifiers)) return false
            if (method.returnType != Float::class.javaPrimitiveType) return false
            if (method.parameterCount != 6) return false
            val p = method.parameterTypes
            return p[0] == Float::class.javaPrimitiveType &&
                p[1].name == FLEXBOX_CLASS_NAME &&
                p[2] == maskClass &&
                p[3].name.startsWith(WORD_PROPS_CLASS_PREFIX) &&
                p[4].name == VIEW_DATA_BINDING_CLASS_NAME &&
                p[5] == Boolean::class.javaPrimitiveType
        }

        internal fun isGradientAnimatorBuilderMethod(
            method: Method,
            maskClass: Class<*>,
            layoutClass: Class<*>,
        ): Boolean {
            if (Modifier.isStatic(method.modifiers)) return false
            if (method.returnType != ArrayList::class.java) return false
            if (method.parameterCount != 9) return false
            val p = method.parameterTypes
            return p[0] == Integer::class.javaObjectType &&
                p[1].isArray && p[1].componentType == maskClass &&
                p[2].name.startsWith(WORD_PROPS_CLASS_PREFIX) &&
                p[3] == List::class.java &&
                p[4] == layoutClass &&
                p[5] == Boolean::class.javaPrimitiveType &&
                p[6] == Boolean::class.javaPrimitiveType &&
                p[7] == Boolean::class.javaPrimitiveType &&
                p[8] == Int::class.javaPrimitiveType
        }

        internal fun isOnBindViewHolderMethod(method: Method): Boolean {
            if (Modifier.isStatic(method.modifiers)) return false
            if (method.returnType != Void.TYPE) return false
            if (method.parameterCount != 2) return false
            val p = method.parameterTypes
            return p[0].name.startsWith(RECYCLER_VIEW_HOLDER_CLASS_PREFIX) &&
                p[1] == Int::class.javaPrimitiveType
        }

        internal fun isAdapterPosToLineIdMethod(method: Method): Boolean {
            if (Modifier.isStatic(method.modifiers)) return false
            if (method.returnType != Int::class.javaPrimitiveType) return false
            if (method.parameterCount != 2) return false
            val p = method.parameterTypes
            return p[0] == Int::class.javaPrimitiveType &&
                p[1] == Boolean::class.javaPrimitiveType
        }

        internal fun isLineDeactivatingMethod(method: Method): Boolean {
            if (Modifier.isStatic(method.modifiers)) return false
            if (method.returnType != Boolean::class.javaPrimitiveType) return false
            if (method.parameterCount != 1) return false
            return method.parameterTypes[0] == Int::class.javaPrimitiveType
        }

        internal fun isTailViewInGroup(group: ViewGroup, target: View): Boolean {
            val count = group.childCount
            if (count <= 0) return false
            if (group is LinearLayout && group.orientation == LinearLayout.HORIZONTAL) {
                val last = group.getChildAt(count - 1) ?: return false
                return last === target || (last is ViewGroup && isTailViewInGroup(last, target))
            }
            for (i in 0 until count) {
                val child = group.getChildAt(i) ?: continue
                if (child === target || (child is ViewGroup && isTailViewInGroup(child, target))) {
                    return true
                }
            }
            return false
        }

        internal fun isLastWordInFlexLine(
            flexbox: ViewGroup,
            endChild: Int,
            wordView: View,
        ): Boolean {
            if (endChild !in 0 until flexbox.childCount) return false
            val endChildView = flexbox.getChildAt(endChild) ?: return false
            return endChildView === wordView ||
                (endChildView is ViewGroup && isTailViewInGroup(endChildView, wordView))
        }

        /** 与 Apple Music `kka.k0` / `kka.i0` / `kka.j0` 完全一致的四段渐变位置计算。 */
        internal fun computeGradientPositions(
            fraction: Float,
            featherFraction: Float,
            isRtl: Boolean,
        ): FloatArray {
            if (fraction == 0f) {
                return if (!isRtl) floatArrayOf(0f, 0f, 0f, 1f) else floatArrayOf(0f, 1f, 1f, 1f)
            }
            if (fraction == 1f) {
                return if (!isRtl) floatArrayOf(0f, 1f, 1f, 1f) else floatArrayOf(0f, 0f, 0f, 1f)
            }
            return if (isRtl) {
                val left = fraction.coerceIn(0f, 1f)
                val right = (fraction + featherFraction).coerceIn(0f, 1f)
                floatArrayOf(0f, left, right, 1f)
            } else {
                val left = (fraction - featherFraction).coerceIn(0f, 1f)
                val right = fraction.coerceIn(0f, 1f)
                floatArrayOf(0f, left, right, 1f)
            }
        }

        internal fun isFractionInProgress(
            fraction: Float,
            featherFraction: Float,
            isRtl: Boolean,
        ): Boolean {
            if (!fraction.isFinite()) return false
            return if (!isRtl) {
                fraction > 0.001f && fraction < 1f + featherFraction - 0.001f
            } else {
                fraction < 0.999f && fraction > -featherFraction + 0.001f
            }
        }

        internal fun isFractionMovingForwardOrEqual(
            candidate: Float,
            baseline: Float,
            isRtl: Boolean,
        ): Boolean {
            if (!candidate.isFinite() || !baseline.isFinite()) return false
            return if (!isRtl) {
                candidate >= baseline - XJA_FIRST_TICK_EPSILON
            } else {
                candidate <= baseline + XJA_FIRST_TICK_EPSILON
            }
        }

        internal fun computeFlexLineTextEndFraction(
            flexbox: ViewGroup,
            startChild: Int,
            endChild: Int,
            featherFraction: Float,
            isRtl: Boolean,
        ): Float? {
            val fMax = maxOf(flexbox.width, flexbox.measuredWidth)
            if (fMax <= 0) return null
            val count = flexbox.childCount
            if (count <= 0 || startChild < 0 || endChild < startChild) return null
            val first = startChild.coerceIn(0, count - 1)
            val last = endChild.coerceIn(first, count - 1)
            var found = false
            var maxRight = Int.MIN_VALUE
            var minLeft = Int.MAX_VALUE
            for (i in first..last) {
                val child = flexbox.getChildAt(i) ?: continue
                if (child.visibility == View.GONE) continue
                found = true
                if (child.right > maxRight) maxRight = child.right
                if (child.left < minLeft) minLeft = child.left
            }
            if (!found) return null
            return if (!isRtl) {
                ((maxRight.toFloat() / fMax.toFloat()) + featherFraction)
                    .coerceIn(0f, 1f + featherFraction)
            } else {
                ((minLeft.toFloat() / fMax.toFloat()) - featherFraction)
                    .coerceIn(-featherFraction, 1f)
            }
        }

        internal fun extractFlexLineSlotTimings(
            plan: AppleLyricsCjkHighlightEngine.LineHighlightPlan?,
            maskRect: Rect?,
            isRtl: Boolean,
        ): List<FlexSlotTiming> {
            if (plan == null || plan.visualLines.isEmpty()) return emptyList()
            val chosenVisualLine = if (plan.visualLines.size == 1 || maskRect == null || maskRect.isEmpty) {
                plan.visualLines.last()
            } else {
                val maskCenterY = (maskRect.top + maskRect.bottom) * 0.5f
                plan.visualLines.minByOrNull { vl ->
                    var sumY = 0f
                    var cnt = 0
                    for (span in vl.spans) {
                        for (idx in span.slotIndices) {
                            val slot = plan.slots.getOrNull(idx) ?: continue
                            sumY += slot.centerY
                            cnt++
                        }
                    }
                    if (cnt == 0) Float.MAX_VALUE else abs(sumY / cnt - maskCenterY)
                } ?: return emptyList()
            }

            val out = ArrayList<FlexSlotTiming>(chosenVisualLine.spans.size * 2)
            for (span in chosenVisualLine.spans) {
                for (k in span.slotIndices.indices) {
                    val slotIdx = span.slotIndices[k]
                    val slot = plan.slots.getOrNull(slotIdx) ?: continue
                    val begin = span.slotBeginMs.getOrElse(k) { span.wordBeginMs }
                    val end = span.slotEndMs.getOrElse(k) { span.wordEndMs }
                    if (!begin.isFinite() || !end.isFinite() || end < begin) continue
                    out.add(
                        FlexSlotTiming(
                            beginMs = begin,
                            endMs = end,
                            restLeft = slot.restLeft,
                            restRight = slot.restRight,
                        ),
                    )
                }
            }
            if (out.size > 1) {
                if (!isRtl) {
                    out.sortBy { it.restLeft }
                } else {
                    out.sortByDescending { it.restRight }
                }
            }
            return out
        }

        internal fun buildTakeoverCurve(
            startFraction: Float,
            textEndFraction: Float,
            featherFraction: Float,
            isRtl: Boolean,
            fMax: Float,
            nowUptimeMs: Long,
            lastWordStartUptimeMs: Long,
            lastWordDurationMs: Int,
            lastWordIsLineEnd: Boolean,
            lastWordStartFraction: Float,
            flexSlots: List<FlexSlotTiming>,
            nowWordTimeMs: Float,
        ): TakeoverCurve {
            val alreadyDone = if (!isRtl) {
                startFraction >= textEndFraction - END_REACHED_EPSILON
            } else {
                startFraction <= textEndFraction + END_REACHED_EPSILON
            }
            if (alreadyDone) return TakeoverCurve.Hold

            // 1) 当前视觉行的最后一个词已经开始原生 dka 扫光：直接沿原 dka 精确剩余时长线性匀速完成，
            //    与切句前一帧速度完全一致（C0 + C1 连续）。
            if (lastWordIsLineEnd && lastWordDurationMs > 0) {
                val rawRemaining = (lastWordStartUptimeMs + lastWordDurationMs - nowUptimeMs)
                val remainingMs = rawRemaining.coerceIn(MIN_REMAINING_MS, MAX_REMAINING_MS).toFloat()
                return TakeoverCurve.Piecewise(
                    listOf(
                        Keyframe(0f, startFraction),
                        Keyframe(remainingMs, textEndFraction),
                    ),
                )
            }

            // 2) 提前切句截断在句尾最后 1+ 个字开唱之前：按原生逐词时间轴与槽位几何分段推进到 textEndFraction。
            if (flexSlots.isNotEmpty() && fMax > 0f) {
                val piecewise = buildPiecewiseFromSlots(
                    startFraction = startFraction,
                    textEndFraction = textEndFraction,
                    isRtl = isRtl,
                    fMax = fMax,
                    flexSlots = flexSlots,
                    nowWordTimeMs = nowWordTimeMs,
                )
                if (piecewise != null) return piecewise
            }

            // 3) 兜底估算（无原生槽位计划时）：按最近词速度推算剩余时长，目标依然是真实文字末端而非容器右端。
            val elapsedOnLast = (nowUptimeMs - lastWordStartUptimeMs).coerceAtLeast(1L)
            val progressed = abs(startFraction - lastWordStartFraction)
            val remainingDist = abs(textEndFraction - startFraction)
            val estimatedMs = (
                if (progressed > 0.005f && elapsedOnLast <= MAX_REMAINING_MS) {
                    (remainingDist / progressed * elapsedOnLast.toFloat()).toLong()
                } else if (lastWordDurationMs > 0) {
                    (lastWordStartUptimeMs + lastWordDurationMs - nowUptimeMs).coerceAtLeast(250L)
                } else {
                    250L
                }
            ).coerceIn(120L, 1_500L).toFloat()

            return TakeoverCurve.Piecewise(
                listOf(
                    Keyframe(0f, startFraction),
                    Keyframe(estimatedMs, textEndFraction),
                ),
            )
        }

        private fun buildPiecewiseFromSlots(
            startFraction: Float,
            textEndFraction: Float,
            isRtl: Boolean,
            fMax: Float,
            flexSlots: List<FlexSlotTiming>,
            nowWordTimeMs: Float,
        ): TakeoverCurve.Piecewise? {
            val lastIdx = flexSlots.lastIndex
            fun slotStartFrac(index: Int): Float = if (!isRtl) {
                (flexSlots[index].restLeft / fMax).coerceIn(0f, 1f)
            } else {
                (flexSlots[index].restRight / fMax).coerceIn(0f, 1f)
            }

            fun slotEndFrac(index: Int): Float = if (index == lastIdx) {
                textEndFraction
            } else if (!isRtl) {
                (flexSlots[index].restRight / fMax).coerceIn(0f, 1f)
            } else {
                (flexSlots[index].restLeft / fMax).coerceIn(0f, 1f)
            }

            fun isStrictlyAhead(candidate: Float, reference: Float): Boolean =
                if (!isRtl) candidate > reference + 0.001f else candidate < reference - 0.001f

            // 通过当前遮罩进度 startFraction 反推苹果原生词时钟，消除播放时钟与 suggestWordOffset 抖动。
            var anchorTimeMs = Float.NaN
            var firstRemainingIdx = -1
            for (idx in flexSlots.indices) {
                val sFrac = slotStartFrac(idx)
                val eFrac = slotEndFrac(idx)
                if (!isStrictlyAhead(eFrac, startFraction)) continue
                firstRemainingIdx = idx
                val span = abs(eFrac - sFrac)
                val containsStart = if (!isRtl) {
                    startFraction in (sFrac - 0.002f)..eFrac
                } else {
                    startFraction in eFrac..(sFrac + 0.002f)
                }
                if (containsStart && span > 0.0005f && flexSlots[idx].endMs > flexSlots[idx].beginMs) {
                    val ratio = (abs(startFraction - sFrac) / span).coerceIn(0f, 1f)
                    anchorTimeMs = flexSlots[idx].beginMs + ratio * (flexSlots[idx].endMs - flexSlots[idx].beginMs)
                }
                break
            }
            if (firstRemainingIdx < 0) return null

            val flexLineEndMs = flexSlots[lastIdx].endMs
            if (!anchorTimeMs.isFinite()) {
                anchorTimeMs = if (nowWordTimeMs.isFinite()) {
                    nowWordTimeMs.coerceAtMost(flexLineEndMs - MIN_REMAINING_MS.toFloat())
                } else {
                    flexSlots[firstRemainingIdx].beginMs
                }
            }
            val rawTotalMs = flexLineEndMs - anchorTimeMs
            if (!rawTotalMs.isFinite() || rawTotalMs < MIN_REMAINING_MS.toFloat() ||
                rawTotalMs > MAX_REMAINING_MS.toFloat()
            ) {
                val clampedTotal = rawTotalMs.coerceIn(MIN_REMAINING_MS.toFloat(), MAX_REMAINING_MS.toFloat())
                return TakeoverCurve.Piecewise(
                    listOf(
                        Keyframe(0f, startFraction),
                        Keyframe(clampedTotal, textEndFraction),
                    ),
                )
            }

            val keyframes = ArrayList<Keyframe>((lastIdx - firstRemainingIdx + 2) * 2)
            keyframes.add(Keyframe(0f, startFraction))
            var prevElapsed = 0f
            var prevFrac = startFraction

            for (idx in firstRemainingIdx..lastIdx) {
                val slot = flexSlots[idx]
                val sFrac = slotStartFrac(idx)
                val eFrac = slotEndFrac(idx)
                val beginElapsed = (slot.beginMs - anchorTimeMs).coerceAtLeast(prevElapsed)
                val endElapsed = (slot.endMs - anchorTimeMs).coerceAtLeast(beginElapsed + 16f)

                if (idx > firstRemainingIdx && beginElapsed > prevElapsed + 2f) {
                    // 保留字间气口停顿：在下一字 beginMs 前保持当前进度不偷跑。
                    keyframes.add(Keyframe(beginElapsed, prevFrac))
                    prevElapsed = beginElapsed
                }
                val targetFrac = if (idx == lastIdx) {
                    textEndFraction
                } else if (isStrictlyAhead(eFrac, prevFrac)) {
                    eFrac
                } else if (isStrictlyAhead(sFrac, prevFrac)) {
                    sFrac
                } else {
                    prevFrac
                }
                keyframes.add(Keyframe(endElapsed, targetFrac))
                prevElapsed = endElapsed
                prevFrac = targetFrac
            }

            return TakeoverCurve.Piecewise(keyframes)
        }

        internal fun evaluateTakeoverCurve(
            curve: TakeoverCurve.Piecewise,
            elapsedMs: Float,
        ): Float {
            val kfs = curve.keyframes
            if (kfs.isEmpty()) return 0f
            if (elapsedMs <= kfs.first().elapsedMs) return kfs.first().fraction
            val last = kfs.last()
            if (elapsedMs >= last.elapsedMs) return last.fraction
            for (i in 1 until kfs.size) {
                val prev = kfs[i - 1]
                val curr = kfs[i]
                if (elapsedMs <= curr.elapsedMs) {
                    val span = curr.elapsedMs - prev.elapsedMs
                    if (span <= 0.001f) return curr.fraction
                    val t = ((elapsedMs - prev.elapsedMs) / span).coerceIn(0f, 1f)
                    return prev.fraction + (curr.fraction - prev.fraction) * t
                }
            }
            return last.fraction
        }
    }
}
