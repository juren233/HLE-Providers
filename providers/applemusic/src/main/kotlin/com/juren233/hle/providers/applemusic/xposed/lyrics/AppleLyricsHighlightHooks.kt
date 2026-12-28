/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.juren233.hle.providers.applemusic.xposed.AppleLyricTextTransform
import com.juren233.hle.providers.applemusic.xposed.AppleLyricsBlurHooks
import com.juren233.hle.providers.applemusic.xposed.AppleMusicHookPoint
import com.juren233.hle.providers.applemusic.xposed.AppleMusicOptimizationGate
import com.juren233.hle.providers.applemusic.xposed.AppleMusicProviderRuntime
import com.juren233.hle.providers.applemusic.xposed.AppleMusicRuntimeMember
import com.juren233.hle.providers.applemusic.xposed.AppleNativeLyricTextCache
import com.juren233.hle.providers.applemusic.xposed.AppleProviderEnvironment
import com.juren233.hle.providers.applemusic.xposed.AppleReflection
import com.juren233.hle.providers.applemusic.xposed.NativeLyricsWordReflectionCache
import com.juren233.hle.providers.applemusic.xposed.ProviderLogger
import com.juren233.hle.providers.applemusic.xposed.appleLyricsActiveAdapterPositions
import com.juren233.hle.providers.applemusic.xposed.appleLyricsChildAdapterPosition
import com.juren233.hle.providers.applemusic.xposed.appleLyricsRecyclerScrollState
import com.juren233.hle.providers.applemusic.xposed.appleRecyclerAdapter
import com.juren233.hle.providers.applemusic.xposed.fillAppleLyricsActiveAdapterPositions
import com.juren233.hle.providers.applemusic.xposed.hooks.ApplePlaybackHooks
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import com.juren233.hle.providers.applemusic.xposed.isAppleLyricsRecyclerView
import com.juren233.hle.providers.applemusic.xposed.resolveAppleLyricsRecyclerView
import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import com.juren233.hyperlyricsenhanced.contract.AppleMusicPreferenceKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Apple Music 歌词页「补全 CJK 歌词高光」与「为歌词高光启用HDR」统一 Hook 编排器。
 *
 * 职责分离：
 * - [hdrWindowController]：仅在 `PlayerLyricsViewFragment` 真实可见且开启 HDR 开关时，在
 *   `AlphaGradientFrameLayout` 屏幕矩形上挂接独立的透明 `TYPE_APPLICATION_PANEL` HDR 子窗口，
 *   **绝不修改宿主 `MainActivity.window.colorMode`**，彻底杜绝 Apple Music 内 `PorterDuff.Mode.ADD`
 *   层溢出造成的应用内全屏 HDR；
 * - [AppleLyricsCjkHighlightEngine]：在开启「补全 CJK 歌词高光」时，对齐原生逐字时间轴与
 *   `CjkLyricsHighlightPolicy` 分词规则，驱动前景 CJK 词视图的 5dp 白色柔光、1.04–1.14x 缩放与
 *   无压字水平避让；
 * - [hdrRenderer]：在独立透明 HDR 子窗口的硬件加速 `Canvas` 上，以精确屏幕偏移与原生水平/上下
 *   遮罩叠绘原生发光词与 CJK 高光词的 1.5x 超采样 `Gainmap` 字形位图。
 */
internal class AppleLyricsHighlightHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val preferences: () -> SharedPreferences?,
    private val playbackHooks: () -> ApplePlaybackHooks,
    private val blurHooks: () -> AppleLyricsBlurHooks,
    private val currentFragment: () -> Any?,
    private val currentSongId: () -> String?,
    private val onCjkHighlightToggled: () -> Unit = {},
) {
    private val coroutineScope by lazy { CoroutineScope(Dispatchers.IO + SupervisorJob()) }
    private val hdrWindowController = AppleLyricsHdrWindowController()
    private val hdrRenderer = AppleLyricsHighlightHdrRenderer()
    private val cjkKaraokeFillHooks = AppleLyricsCjkKaraokeFillHooks(
        runtime = runtime,
        isEnabled = ::isCompleteCjkHighlightEnabled,
        isPlaying = { playbackHooks().isPlaying() },
        smoothPlaybackPositionMs = ::resolveSmoothPlaybackPositionMs,
        activeAdapterPositions = { adapter -> blurHooks().appleLyricsActiveAdapterPositions(adapter) },
        cachedLinePlan = { flexbox -> linePlanCache[flexbox]?.plan },
    )
    private val pronunciationAlignHooks = AppleLyricsPronunciationAlignHooks(
        runtime = runtime,
        isEnabled = ::isCompleteCjkHighlightEnabled,
        ensureSegmenterWarmedUpAsync = ::ensureSegmenterWarmedUp,
    )
    private val segmenterWarmUpScheduled = AtomicBoolean(false)

    private val alphaContainerHookHitLogged = AtomicBoolean(false)
    private val cjkHighlightHitLogged = AtomicBoolean(false)
    private val hdrOverlayHitLogged = AtomicBoolean(false)
    private var lastCjkDiagKey: String = ""

    private val lyricsNativeTarget by lazy {
        runtime.hookResolver.resolveClass(AppleMusicHookPoint.LYRICS_VIEW_MODEL_LOAD).target
    }
    private val gradientMaskTarget by lazy {
        runCatching {
            runtime.hookResolver.resolveClass(AppleMusicHookPoint.LYRICS_GRADIENT_MASK_UPDATE).target
        }.getOrNull()
    }

    private var activeLyricsVisible: Boolean = false
    private var fragmentLifecycleEverSeen: Boolean = false
    private var lastBottomSheetSlideOffset: Float = 1f
    private var lastOverlayHadDraws: Boolean = false
    private var lastOverlaySignature: Long = 0L
    private var lastLayoutFadeSignature: Long = 0L
    private var overlayInvalidatedThisFrame: Boolean = false
    private var frameFadeSpecCached: Boolean = false
    private var lastFullVisibilityCheckElapsedMs: Long = 0L
    private var lastFullVisibilityResult: Boolean = false
    private var lastOverlaySyncElapsedMs: Long = 0L
    private var lastSyncedContainerW: Int = -1
    private var lastSyncedContainerH: Int = -1
    private var frameSnapshotValid: Boolean = false
    private var frameSnapshotPositionMs: Double = Double.NaN
    private var cachedCjkPrefEnabled: Boolean? = null
    private var cachedHdrPrefEnabled: Boolean? = null
    private var lyricsContainerRef: WeakReference<ViewGroup>? = null
    private var lyricsRecyclerRef: WeakReference<ViewGroup>? = null

    /** 容器焦点/卸载监听，确保弹窗、分享面板、切换页面或应用时立即卸载 HDR 子窗口。 */
    private var watchedContainerRef: WeakReference<ViewGroup>? = null
    private var containerAttachListener: View.OnAttachStateChangeListener? = null
    private var containerFocusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null

    private val tmpVisibleRect = Rect()
    private val tmpBoundsRect = Rect()
    private val tmpContainerLoc = IntArray(2)
    private val tmpOverlayLoc = IntArray(2)
    private val tmpOccluderLoc = IntArray(2)
    private val tmpRestPos = FloatArray(2)
    private val containerFadeSpecScratch = AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec()
    private val occluderRectsScratch = ArrayList<RectF>(4)
    private val occluderRectPool = Array(4) { RectF() }
    private var occluderParentRef: WeakReference<ViewGroup>? = null
    private var cachedTranslationsButtonRef: WeakReference<View>? = null
    private var cachedVocalCtrlRef: WeakReference<View>? = null

    /** CJK 行高光规划缓存：按前景 `karaoke_line_flexbox` 实例缓存，布局或文本变化时自动失效。 */
    private data class CachedLinePlan(
        val songId: String?,
        val adapterPos: Int,
        val width: Int,
        val childSignature: Int,
        val plan: AppleLyricsCjkHighlightEngine.LineHighlightPlan?,
    )

    private class CachedWordViews(
        val childCount: Int,
        val firstChildRef: WeakReference<View>?,
        val lastChildRef: WeakReference<View>?,
        val hasNestedGroup: Boolean,
        val nestedStructureSig: Int,
        val allWords: List<TextView>,
        var visibleSignature: Int,
        var visibleWords: List<TextView>,
    )

    private class CachedVectorGetMethod(
        val method: Method,
        val takesLongIndex: Boolean,
    )

    private class GlowingRowSnapshot(
        val flexbox: ViewGroup,
        val wordViews: List<TextView>,
        val cjkStates: Map<View, AppleLyricsCjkHighlightEngine.SlotFrameState>?,
        val hdrAlphaMultiplier: Float = 1f,
        var masks: List<AppleLyricsHighlightHdrRenderer.FlexboxMaskSnapshot> = emptyList(),
    )

    private class SettlingViewEntry(
        val viewRef: WeakReference<TextView>,
        val startScale: Float,
        val startTranslationX: Float,
        val startGlowAlpha: Int,
    )

    private class SettlingRowState(
        val songId: String?,
        val adapterPos: Int,
        val startElapsedMs: Long,
        val startDelayMs: Long,
        val scaleDurationMs: Long,
        val glowDurationMs: Long,
        val useSwitchCurve: Boolean,
        val entries: List<SettlingViewEntry>,
    )

    private sealed class NativeWordResolution {
        data object LyricsNotReady : NativeWordResolution()
        data object NoMatch : NativeWordResolution()
        data class Matched(
            val words: List<AppleLyricsCjkHighlightEngine.TimedWord>,
            val leaveMs: Float?,
            val lineSwitchStartMs: Float? = null,
            val lineSwitchEndMs: Float? = null,
        ) : NativeWordResolution()
    }

    private data class CachedNativeLineData(
        val lineIdx: Int,
        val beginMs: Float,
        val endMs: Float?,
        val words: List<AppleLyricsCjkHighlightEngine.TimedWord>,
        val normalizedText: String,
        val simplifiedNormalizedText: String?,
        val coreText: String,
        val simplifiedCoreText: String?,
    )

    private class CachedSongLyricsIndex(
        val lyricsIdentity: Int,
        val lineCount: Int,
        val simplifyActive: Boolean,
        val lines: Array<CachedNativeLineData?>,
        val parsedEmpty: BooleanArray,
        val begins: FloatArray,
        val ends: FloatArray,
        var lastMatchedLineIdx: Int = -1,
    )

    private val linePlanCache = WeakIdentityMap<ViewGroup, CachedLinePlan>()
    private val flexboxByRowCache = WeakIdentityMap<View, WeakReference<ViewGroup>>()
    private val wordViewsByFlexboxCache = WeakIdentityMap<ViewGroup, CachedWordViews>()
    private val vectorGetMethodCache = ConcurrentHashMap<Class<*>, CachedVectorGetMethod>()
    private val missingVectorGetClasses = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())
    private val lineAtMethodCache = ConcurrentHashMap<Class<*>, Method>()
    private var cachedSongLyricsIndex: CachedSongLyricsIndex? = null
    private val activeCjkStatesByFlexbox =
        WeakIdentityMap<ViewGroup, IdentityHashMap<View, AppleLyricsCjkHighlightEngine.SlotFrameState>>()
    private val settlingRowsByFlexbox = WeakIdentityMap<ViewGroup, SettlingRowState>()
    private val outgoingSwitchPosByFlexbox = WeakIdentityMap<ViewGroup, Double>()
    private val managedCjkViews =
        Collections.newSetFromMap(WeakHashMap<TextView, Boolean>())
    private var lastObservedSongId: String? = null
    private var lastActiveAdapterPositions: Set<Int> = emptySet()
    private var outgoingAdapterPositions: Set<Int> = emptySet()

    /** 每帧复用工作集，降低 120Hz GC 分配。 */
    private val touchedViewsScratch = Collections.newSetFromMap(IdentityHashMap<TextView, Boolean>())
    private val toResetScratch = ArrayList<TextView>(16)
    private val visibleAdapterPositionsScratch = HashSet<Int>(16)
    private val activePositionsScratch = HashSet<Int>(8)
    private val glowingRowsScratch = ArrayList<GlowingRowSnapshot>(8)
    private val rowMasksPool = ArrayList<ArrayList<AppleLyricsHighlightHdrRenderer.FlexboxMaskSnapshot>>(8)
    private val maskSnapshotPool = ArrayList<AppleLyricsHighlightHdrRenderer.FlexboxMaskSnapshot>(16)
    private var rowMasksPoolCursor: Int = 0
    private var maskSnapshotPoolCursor: Int = 0
    private val tmpSigFlexPos = FloatArray(2)

    /** 反射缓存：`FullWidthAlphaGradientFlexboxLayout` 遮罩访问与 `AlphaGradientFrameLayout` 渐隐读取。 */
    private var fadeSizesMethod: Method? = null
    private var topFadeColorsMethod: Method? = null
    private var topFadePositionsMethod: Method? = null
    private var bottomFadeColorsMethod: Method? = null
    private var bottomFadePositionsMethod: Method? = null
    private var fadeMethodsResolved: Boolean = false
    private var getAllMasksMethod: Method? = null
    private var getAllMasksResolved: Boolean = false
    private var maskRectField: Field? = null
    private var maskColorsField: Field? = null
    private var maskPositionsField: Field? = null
    private var maskFieldsResolved: Boolean = false
    private var renderEffectAccessorResolved: Boolean = false
    private var renderEffectGetter: Method? = null
    private var renderEffectField: Field? = null

    /** 资源 ID 缓存（按包内资源名懒解析）。 */
    private var cachedLyricsMainContentId: Int = UNRESOLVED_RES_ID
    private var cachedKaraokeLineFlexboxId: Int = UNRESOLVED_RES_ID
    private var cachedSongLyricsWordId: Int = UNRESOLVED_RES_ID
    private var cachedRecyclerGradientsId: Int = UNRESOLVED_RES_ID
    private var cachedTranslationsButtonId: Int = UNRESOLVED_RES_ID
    private var cachedVocalCtrlId: Int = UNRESOLVED_RES_ID

    /** 播放时钟平滑插值锚点，避免 ExoPlayer 采样步进导致缩放/退光卡顿。 */
    private var clockAnchorPositionMs: Long = -1L
    private var clockAnchorElapsedMs: Long = 0L
    private var lastPositionProgressElapsedMs: Long = 0L
    private var lastFramePositionMs: Double = Double.NaN

    private var frameLoopScheduled: Boolean = false
    private val frameCallback = Choreographer.FrameCallback {
        frameLoopScheduled = false
        onChoreographerFrame()
    }

    init {
        hdrWindowController.onHeadroomChanged = {
            lastOverlaySignature = 0L
            val container = lyricsContainerRef?.get()
            if (container != null && isLyricsPageStrictlyVisible(container)) {
                syncOverlayHdrState(container)
                scheduleNextFrame()
            } else {
                hdrWindowController.release()
            }
        }
        hdrWindowController.onDrawOverlay = { overlayView, canvas, hdrRatio ->
            drawHdrOverlay(overlayView, canvas, hdrRatio)
        }
    }

    private fun refreshPreferenceCache() {
        val prefs = preferences() ?: return
        cachedCjkPrefEnabled = prefs.getBoolean(
            AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_COMPLETE_CJK_LYRICS_HIGHLIGHT,
            AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_COMPLETE_CJK_LYRICS_HIGHLIGHT,
        )
        cachedHdrPrefEnabled = prefs.getBoolean(
            AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_LYRICS_HIGHLIGHT_HDR,
            AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_LYRICS_HIGHLIGHT_HDR,
        )
    }

    fun isCompleteCjkHighlightEnabled(): Boolean {
        if (!AppleMusicOptimizationGate.isEnabled()) return false
        cachedCjkPrefEnabled?.let { return it }
        val prefs = preferences()
            ?: return AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_COMPLETE_CJK_LYRICS_HIGHLIGHT
        return prefs.getBoolean(
            AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_COMPLETE_CJK_LYRICS_HIGHLIGHT,
            AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_COMPLETE_CJK_LYRICS_HIGHLIGHT,
        ).also { cachedCjkPrefEnabled = it }
    }

    fun isLyricsHighlightHdrEnabled(): Boolean {
        if (!AppleMusicOptimizationGate.isEnabled()) return false
        cachedHdrPrefEnabled?.let { return it }
        val prefs = preferences()
            ?: return AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_LYRICS_HIGHLIGHT_HDR
        return prefs.getBoolean(
            AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_LYRICS_HIGHLIGHT_HDR,
            AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_LYRICS_HIGHLIGHT_HDR,
        ).also { cachedHdrPrefEnabled = it }
    }

    fun onPreferenceChanged() {
        runtime.mainHandler.post {
            val previousCjkEnabled = cachedCjkPrefEnabled
            refreshPreferenceCache()
            invalidateFullVisibilityCheck()
            val cjkEnabled = isCompleteCjkHighlightEnabled()
            val hdrEnabled = isLyricsHighlightHdrEnabled()
            if (cjkEnabled) {
                ensureSegmenterWarmedUp()
            } else {
                resetAllCjkHighlightState()
                linePlanCache.clear()
            }
            if (!hdrEnabled) {
                lastOverlayHadDraws = false
                frameSnapshotValid = false
                glowingRowsScratch.clear()
                hdrWindowController.release()
                hdrRenderer.clearCache()
            }
            if (!cjkEnabled && !hdrEnabled) {
                cancelFrameLoop()
            }
            if (previousCjkEnabled != null && previousCjkEnabled != cjkEnabled) {
                linePlanCache.clear()
                onCjkHighlightToggled()
            }
            val container = lyricsContainerRef?.get()
            if (container != null && isLyricsPageStrictlyVisible(container)) {
                syncOverlayHdrState(container)
                if (cjkEnabled || hdrEnabled) {
                    scheduleNextFrame()
                }
                container.invalidate()
            } else {
                hdrWindowController.release()
            }
        }
    }

    fun hookAppleLyricsHighlight() {
        val installed = mutableListOf<String>()
        val failed = mutableListOf<String>()

        if (isCompleteCjkHighlightEnabled()) {
            ensureSegmenterWarmedUp()
        }

        // 1) 监听 PlayerLyricsViewFragment 显隐与生命周期，严格限定透明 HDR 子窗口与动画帧循环作用域。
        installFragmentLifecycleHook(
            point = AppleMusicHookPoint.LYRICS_UI_ON_RESUME,
            label = "PlayerLyricsViewFragment.onResume",
            installed = installed,
            failed = failed,
        ) { fragment, _ ->
            fragmentLifecycleEverSeen = true
            val visible = !isFragmentHidden(fragment)
            if (visible && lastBottomSheetSlideOffset <= BOTTOM_SHEET_HIDE_THRESHOLD) {
                // 冷启动或直接点开歌词页进入 onResume 时，复位折叠滑块状态，交由物理可见性进一步校验。
                lastBottomSheetSlideOffset = 1f
            }
            onFragmentVisibilityChanged(fragment, visible = visible, reason = "onResume")
        }
        installFragmentLifecycleHook(
            point = AppleMusicHookPoint.LYRICS_UI_ON_PAUSE,
            label = "PlayerLyricsViewFragment.onPause",
            installed = installed,
            failed = failed,
        ) { fragment, _ ->
            fragmentLifecycleEverSeen = true
            onFragmentVisibilityChanged(fragment, visible = false, reason = "onPause")
        }
        installFragmentLifecycleHook(
            point = AppleMusicHookPoint.LYRICS_UI_ON_HIDDEN_CHANGED,
            label = "PlayerLyricsViewFragment.onHiddenChanged",
            installed = installed,
            failed = failed,
        ) { fragment, args ->
            fragmentLifecycleEverSeen = true
            val hidden = args.firstOrNull() as? Boolean ?: false
            if (!hidden && lastBottomSheetSlideOffset <= BOTTOM_SHEET_HIDE_THRESHOLD) {
                lastBottomSheetSlideOffset = 1f
            }
            onFragmentVisibilityChanged(
                fragment = fragment,
                visible = !hidden && isFragmentResumed(fragment),
                reason = if (hidden) "onHiddenChanged(true)" else "onHiddenChanged(false)",
            )
        }
        installFragmentLifecycleHook(
            point = AppleMusicHookPoint.LYRICS_UI_ON_DESTROY_VIEW,
            label = "PlayerLyricsViewFragment.onDestroyView",
            installed = installed,
            failed = failed,
        ) { fragment, _ ->
            fragmentLifecycleEverSeen = true
            onFragmentDestroyed(fragment)
        }
        installFragmentLifecycleHook(
            point = AppleMusicHookPoint.LYRICS_UI_ON_BOTTOM_SHEET_SLIDE,
            label = "PlayerLyricsViewFragment.onBottomSheetSlide",
            installed = installed,
            failed = failed,
        ) { fragment, args ->
            val slideOffset = (args.firstOrNull() as? Number)?.toFloat() ?: return@installFragmentLifecycleHook
            fragmentLifecycleEverSeen = true
            lastBottomSheetSlideOffset = slideOffset
            if (slideOffset < BOTTOM_SHEET_VISIBLE_THRESHOLD) {
                if (activeLyricsVisible || hdrWindowController.isOverlayAttached) {
                    onFragmentVisibilityChanged(fragment, visible = false, reason = "bottom_sheet_slide")
                }
            } else if (slideOffset >= BOTTOM_SHEET_EXPANDED_THRESHOLD &&
                !activeLyricsVisible &&
                isFragmentResumed(fragment) &&
                !isFragmentHidden(fragment)
            ) {
                onFragmentVisibilityChanged(fragment, visible = true, reason = "bottom_sheet_expanded")
            } else if (slideOffset >= BOTTOM_SHEET_SETTLED_THRESHOLD &&
                activeLyricsVisible &&
                isLyricsHighlightHdrEnabled() &&
                !hdrWindowController.isOverlayAttached
            ) {
                val container = lyricsContainerRef?.get()
                if (container != null && isLyricsPageVisibleFast(container)) {
                    syncOverlayHdrState(container)
                    scheduleNextFrame()
                }
            }
        }

        // 2) Hook AlphaGradientFrameLayout.dispatchDraw(Canvas) 的 after：
        //    不触碰宿主 Canvas 或 Window colorMode，仅同步透明 HDR 子窗口边界/重绘并驱动 CJK 帧循环。
        runCatching {
            val resolved = runtime.hookResolver.resolveMethod(
                AppleMusicHookPoint.LYRICS_ALPHA_GRADIENT_CONTAINER,
            )
            runtime.hookRegistrar.installHook(
                executable = resolved.method,
                after = { chain, _ ->
                    val container = chain.thisObject as? ViewGroup ?: return@installHook
                    onAlphaGradientDispatchDrawAfter(container)
                },
            )
            installed += "${resolved.method.declaringClass.simpleName}.${resolved.method.name}"
        }.onFailure { throwable ->
            failed += "AlphaGradientFrameLayout.dispatchDraw:${throwable.javaClass.simpleName}"
            ProviderLogger.error("Apple Music 歌词高光容器 dispatchDraw Hook 安装失败", throwable)
        }

        // 3) Hook CJK 行末/句末逐字遮罩推进（并入「补全 CJK 歌词高光」开关）：
        //    补齐 CJK 行末羽化、移除 RUSH_GRADIENT 猛冲并平滑接管提前切句时的 250ms 冲刺。
        cjkKaraokeFillHooks.installHooks(installed = installed, failed = failed)

        // 4) Hook TTML 预拆错词与 kka.Z 同词发音分组合并（并入「补全 CJK 歌词高光」开关）：
        //    以 CJK 分词统一发音歌词排版，避免与高光分词碰撞导致错位与断裂。
        pronunciationAlignHooks.installHooks(installed = installed, failed = failed)

        ProviderLogger.info(
            "Apple Music 歌词高光与 HDR Hook 已安装: installed=$installed, failed=$failed",
        )
    }

    private fun installFragmentLifecycleHook(
        point: AppleMusicHookPoint,
        label: String,
        installed: MutableList<String>,
        failed: MutableList<String>,
        onAfter: (fragment: Any, args: List<Any?>) -> Unit,
    ) {
        runCatching {
            val resolved = runtime.hookResolver.resolveMethod(point)
            runtime.hookRegistrar.installHook(
                executable = resolved.method,
                after = { chain, _ ->
                    val fragment = chain.thisObject ?: return@installHook
                    onAfter(fragment, chain.args)
                },
            )
            installed += label
        }.onFailure { throwable ->
            failed += "$label:${throwable.javaClass.simpleName}"
        }
    }

    private fun ensureSegmenterWarmedUp() {
        if (!segmenterWarmUpScheduled.compareAndSet(false, true)) return
        val app = runtime.application
        val apkPath = runtime.host.moduleApkPath
        coroutineScope.launch {
            runCatching {
                CjkLyricsHighlightPolicy.warmUpOfflineSegmenter(app, apkPath)
            }
        }
    }

    private fun isFragmentHidden(fragment: Any): Boolean =
        runCatching {
            AppleReflection.call(fragment, "isHidden") as? Boolean
        }.getOrNull() == true

    private fun isFragmentResumed(fragment: Any): Boolean =
        runCatching {
            AppleReflection.call(fragment, "isResumed") as? Boolean
        }.getOrNull() != false

    private fun isCurrentFragmentActive(): Boolean {
        val fragment = currentFragment() ?: return true
        return isFragmentResumed(fragment) && !isFragmentHidden(fragment)
    }

    private fun onFragmentVisibilityChanged(fragment: Any, visible: Boolean, reason: String) {
        refreshPreferenceCache()
        invalidateFullVisibilityCheck()
        if (!visible) {
            onLyricsHidden(reason)
            return
        }
        activeLyricsVisible = true
        val cjkEnabled = isCompleteCjkHighlightEnabled()
        val hdrEnabled = isLyricsHighlightHdrEnabled()
        val recycler = blurHooks().resolveAppleLyricsRecyclerView(fragment) as? ViewGroup
        if (recycler != null) {
            lyricsRecyclerRef = WeakReference(recycler)
            (recycler.parent as? ViewGroup)?.let { parent ->
                lyricsContainerRef = WeakReference(parent)
                ensureContainerWatchers(parent)
                if (isLyricsPageStrictlyVisible(parent)) {
                    syncOverlayHdrState(parent)
                    if (cjkEnabled || hdrEnabled) {
                        scheduleNextFrame()
                    }
                } else {
                    hdrWindowController.release()
                }
            }
        }
        if (cjkEnabled) {
            ensureSegmenterWarmedUp()
            scheduleNextFrame()
        } else if (hdrEnabled) {
            scheduleNextFrame()
        }
    }

    private fun onLyricsHidden(reason: String) {
        activeLyricsVisible = false
        lastOverlayHadDraws = false
        frameSnapshotValid = false
        glowingRowsScratch.clear()
        invalidateFullVisibilityCheck()
        cancelFrameLoop()
        resetAllCjkHighlightState()
        if (hdrWindowController.isOverlayAttached) {
            hdrWindowController.release()
        }
        logCjkDiagOnce("hidden|$reason") {
            "Apple Music 歌词高光已暂停 (reason=$reason)"
        }
    }

    private fun onFragmentDestroyed(fragment: Any) {
        val current = currentFragment()
        if (current != null && current !== fragment) return
        activeLyricsVisible = false
        lastOverlayHadDraws = false
        lastBottomSheetSlideOffset = 1f
        frameSnapshotValid = false
        glowingRowsScratch.clear()
        invalidateFullVisibilityCheck()
        cancelFrameLoop()
        resetAllCjkHighlightState()
        lastObservedSongId = null
        linePlanCache.clear()
        flexboxByRowCache.clear()
        wordViewsByFlexboxCache.clear()
        detachContainerWatchers()
        lyricsContainerRef = null
        lyricsRecyclerRef = null
        hdrWindowController.release()
        hdrRenderer.clearCache()
    }

    private fun ensureContainerWatchers(container: ViewGroup) {
        if (watchedContainerRef?.get() === container) return
        detachContainerWatchers()
        val containerRef = WeakReference(container)
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (lyricsContainerRef?.get() === v) {
                    onLyricsHidden("container_detached")
                } else if (hdrWindowController.isOverlayAttached) {
                    hdrWindowController.release()
                }
            }
        }
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            invalidateFullVisibilityCheck()
            val target = containerRef.get()
            if (!hasFocus || target == null) {
                // 弹窗、菜单、分享面板或系统覆盖层抢焦时立即撤下透明 HDR 子窗口，避免覆盖或残留高亮。
                lastOverlayHadDraws = false
                frameSnapshotValid = false
                glowingRowsScratch.clear()
                hdrWindowController.release()
                return@OnWindowFocusChangeListener
            }
            if (isLyricsPageStrictlyVisible(target)) {
                syncOverlayHdrState(target)
                if (isCompleteCjkHighlightEnabled() || isLyricsHighlightHdrEnabled()) {
                    scheduleNextFrame()
                }
            }
        }
        container.addOnAttachStateChangeListener(attachListener)
        runCatching { container.viewTreeObserver.addOnWindowFocusChangeListener(focusListener) }
        watchedContainerRef = containerRef
        containerAttachListener = attachListener
        containerFocusListener = focusListener
    }

    private fun detachContainerWatchers() {
        val old = watchedContainerRef?.get()
        val attach = containerAttachListener
        val focus = containerFocusListener
        watchedContainerRef = null
        containerAttachListener = null
        containerFocusListener = null
        if (old != null) {
            if (attach != null) {
                runCatching { old.removeOnAttachStateChangeListener(attach) }
            }
            if (focus != null) {
                runCatching {
                    val vto = old.viewTreeObserver
                    if (vto.isAlive) vto.removeOnWindowFocusChangeListener(focus)
                }
            }
        }
    }

    private fun isLyricsContainerPhysicallyVisible(container: ViewGroup): Boolean {
        if (!container.isAttachedToWindow ||
            !container.isShown ||
            container.windowVisibility != View.VISIBLE ||
            !container.hasWindowFocus()
        ) {
            return false
        }
        val w = container.width
        val h = container.height
        if (w <= 0 || h <= 0) return false
        if (!container.getGlobalVisibleRect(tmpVisibleRect)) return false
        if (tmpVisibleRect.width() < (w * 0.5f).toInt() ||
            tmpVisibleRect.height() < (h * 0.5f).toInt()
        ) {
            return false
        }
        container.getLocationOnScreen(tmpContainerLoc)
        val displayHeight = container.resources.displayMetrics.heightPixels
        if (displayHeight > 0 && (tmpContainerLoc[1] >= displayHeight || tmpContainerLoc[1] + h <= 0)) {
            return false
        }
        return true
    }

    private fun invalidateFullVisibilityCheck() {
        lastFullVisibilityCheckElapsedMs = 0L
        lastFullVisibilityResult = false
        lastOverlaySyncElapsedMs = 0L
        lastSyncedContainerW = -1
        lastSyncedContainerH = -1
    }

    private fun isLyricsPageStrictlyVisible(container: ViewGroup?): Boolean {
        if (container == null) return false
        val result = if (!activeLyricsVisible || lastBottomSheetSlideOffset < BOTTOM_SHEET_VISIBLE_THRESHOLD) {
            false
        } else if (!isCurrentFragmentActive()) {
            false
        } else {
            isLyricsContainerPhysicallyVisible(container)
        }
        lastFullVisibilityCheckElapsedMs = SystemClock.elapsedRealtime()
        lastFullVisibilityResult = result
        return result
    }

    private fun isLyricsPageVisibleFast(container: ViewGroup?): Boolean {
        if (container == null) return false
        if (!activeLyricsVisible || lastBottomSheetSlideOffset < BOTTOM_SHEET_VISIBLE_THRESHOLD) {
            return false
        }
        if (!container.isAttachedToWindow ||
            !container.isShown ||
            container.windowVisibility != View.VISIBLE ||
            !container.hasWindowFocus()
        ) {
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (lastFullVisibilityCheckElapsedMs > 0L &&
            now - lastFullVisibilityCheckElapsedMs < VISIBILITY_RECHECK_INTERVAL_MS
        ) {
            return lastFullVisibilityResult
        }
        return isLyricsPageStrictlyVisible(container)
    }

    private fun onAlphaGradientDispatchDrawAfter(container: ViewGroup) {
        val cjkEnabled = isCompleteCjkHighlightEnabled()
        val hdrEnabled = isLyricsHighlightHdrEnabled()
        if (!cjkEnabled && !hdrEnabled) {
            if (hdrWindowController.isOverlayAttached) {
                lastOverlayHadDraws = false
                frameSnapshotValid = false
                glowingRowsScratch.clear()
                hdrWindowController.release()
            }
            return
        }
        val cachedRecycler = if (lyricsContainerRef?.get() === container) {
            lyricsRecyclerRef?.get()?.takeIf { it.isAttachedToWindow && it.parent != null }
        } else {
            null
        }
        val recycler = cachedRecycler ?: resolveLyricsRecyclerFromContainer(container) ?: return
        if (AppleProviderEnvironment.diagnosticsEnabled &&
            alphaContainerHookHitLogged.compareAndSet(false, true)
        ) {
            ProviderLogger.diagnostic(
                "Apple Music 歌词高光容器 Hook 首次命中: container=${container.javaClass.simpleName}, " +
                    "cjk=$cjkEnabled, hdr=$hdrEnabled",
            )
        }
        if (lyricsContainerRef?.get() !== container) {
            lyricsContainerRef = WeakReference(container)
            invalidateFullVisibilityCheck()
        }
        if (lyricsRecyclerRef?.get() !== recycler) {
            lyricsRecyclerRef = WeakReference(recycler)
        }
        ensureContainerWatchers(container)

        // 仅在尚未收到任何 Fragment 生命周期隐藏事件且容器当前物理可见时，允许冷进入歌词页激活；
        // 绝不在折叠播放页或切回首页后从后台 dispatchDraw 复活 activeLyricsVisible。
        if (!activeLyricsVisible &&
            !fragmentLifecycleEverSeen &&
            isCurrentFragmentActive() &&
            isLyricsContainerPhysicallyVisible(container)
        ) {
            activeLyricsVisible = true
            invalidateFullVisibilityCheck()
        }

        if (!isLyricsPageVisibleFast(container)) {
            if (hdrWindowController.isOverlayAttached) {
                lastOverlayHadDraws = false
                frameSnapshotValid = false
                glowingRowsScratch.clear()
                hdrWindowController.release()
            }
            if (frameLoopScheduled || managedCjkViews.isNotEmpty()) {
                cancelFrameLoop()
                resetAllCjkHighlightState()
            }
            return
        }

        if (cjkEnabled) {
            ensureSegmenterWarmedUp()
        }

        if (hdrEnabled) {
            val now = SystemClock.elapsedRealtime()
            val needsSync = !hdrWindowController.isOverlayAttached ||
                !hdrWindowController.hasMeasuredHdrHeadroom ||
                container.width != lastSyncedContainerW ||
                container.height != lastSyncedContainerH ||
                now - lastOverlaySyncElapsedMs >= OVERLAY_SYNC_INTERVAL_MS
            if (needsSync) {
                syncOverlayHdrState(container)
            }
        } else if (hdrWindowController.isOverlayAttached) {
            lastOverlayHadDraws = false
            frameSnapshotValid = false
            glowingRowsScratch.clear()
            hdrWindowController.release()
        }

        // 若滚动或播控栏渐隐动画在本帧 dispatchDraw 改变了发光行位置或 AlphaGradientFrameLayout 淡出参数，
        // 仅在本帧尚未安排 HDR 重绘时做极轻量容器/淡出指纹校验并即时刷新，绝不触碰 maskPools 也不重复采样遮罩。
        if (hdrEnabled &&
            !overlayInvalidatedThisFrame &&
            hdrWindowController.isOverlayAttached &&
            hdrWindowController.activeTargetRatio > CjkLyricsHighlightPolicy.HDR_HEADROOM_EPSILON &&
            glowingRowsScratch.isNotEmpty()
        ) {
            val fadeSpec = readAlphaGradientFadeSpec(container)
            val occluders = collectContainerOccluderRects(container)
            val layoutFadeSig = computeContainerLayoutAndFadeSignature(
                container = container,
                rows = glowingRowsScratch,
                fadeSpec = fadeSpec,
                occluderRects = occluders,
            )
            if (layoutFadeSig != lastLayoutFadeSignature) {
                lastLayoutFadeSignature = layoutFadeSig
                frameFadeSpecCached = true
                frameSnapshotValid = true
                frameSnapshotPositionMs = if (lastFramePositionMs.isFinite()) {
                    lastFramePositionMs
                } else {
                    resolveSmoothPlaybackPositionMs()
                }
                overlayInvalidatedThisFrame = true
                hdrWindowController.invalidateOverlay()
            }
        }

        // 统一唤醒 Choreographer CALLBACK_ANIMATION，同步完成 CJK 状态更新与下一帧发光行筛选。
        if (recycler.isAttachedToWindow && recycler.windowVisibility == View.VISIBLE) {
            scheduleNextFrame()
        }
    }

    private fun drawHdrOverlay(overlayView: View, canvas: Canvas, hdrRatio: Float) {
        if (!isLyricsHighlightHdrEnabled() ||
            hdrRatio <= CjkLyricsHighlightPolicy.HDR_HEADROOM_EPSILON ||
            !canvas.isHardwareAccelerated
        ) {
            frameSnapshotValid = false
            lastOverlayHadDraws = false
            return
        }
        val container = lyricsContainerRef?.get()
        if (container == null || !isLyricsPageVisibleFast(container)) {
            frameSnapshotValid = false
            lastOverlayHadDraws = false
            return
        }

        if (!frameSnapshotValid) {
            // 仅在系统/窗口自身重绘（如尺寸变化、首次 attach）而未经过 onChoreographerFrame 时兜底扫描一次。
            resetMaskPools()
            val recycler = lyricsRecyclerRef?.get() ?: run {
                lastOverlayHadDraws = false
                return
            }
            val adapter = blurHooks().appleRecyclerAdapter(recycler) ?: run {
                lastOverlayHadDraws = false
                return
            }
            blurHooks().fillAppleLyricsActiveAdapterPositions(adapter, activePositionsScratch)
            val activePositions = activePositionsScratch
            val blurSuspendedForScroll = blurHooks().appleLyricsRecyclerScrollState(recycler) !=
                AppleLyricsBlurHooks.APPLE_LYRICS_SCROLL_STATE_IDLE ||
                blurHooks().blurState.withExistingRuntimeState(recycler) { it.suspendedForScroll } == true
            val cjkEnabled = isCompleteCjkHighlightEnabled()
            glowingRowsScratch.clear()
            for (i in 0 until recycler.childCount) {
                val rowView = recycler.getChildAt(i) ?: continue
                if (rowView.visibility != View.VISIBLE || rowView.alpha <= 0.01f) continue
                val blurAtten = resolveRowHdrBlurAttenuation(rowView)
                if (blurAtten <= 0.01f) continue
                val adapterPos = blurHooks().appleLyricsChildAdapterPosition(recycler, rowView)
                if (activePositions.isNotEmpty() && adapterPos >= 0 && adapterPos !in activePositions) {
                    continue
                }
                if (activePositions.isEmpty() && blurSuspendedForScroll) {
                    continue
                }
                val flexbox = findKaraokeLineFlexbox(rowView) ?: continue
                val wordViews = collectForegroundWordViews(flexbox)
                if (wordViews.isEmpty()) continue
                val cjkStates = if (cjkEnabled) activeCjkStatesByFlexbox[flexbox] else null
                if ((cjkStates != null && cjkStates.isNotEmpty()) || hasAnyNativeGlowingWord(wordViews)) {
                    glowingRowsScratch.add(GlowingRowSnapshot(flexbox, wordViews, cjkStates, blurAtten))
                }
            }
            frameSnapshotPositionMs = resolveSmoothPlaybackPositionMs()
        }

        if (glowingRowsScratch.isEmpty()) {
            frameSnapshotValid = false
            frameFadeSpecCached = false
            overlayInvalidatedThisFrame = false
            lastOverlayHadDraws = false
            return
        }

        val fadeSpec = if (frameFadeSpecCached) {
            containerFadeSpecScratch.takeIf { it.containerHeight > 0f }
        } else {
            readAlphaGradientFadeSpec(container)
        }
        val occluders = if (frameFadeSpecCached) {
            occluderRectsScratch
        } else {
            collectContainerOccluderRects(container)
        }
        val positionMs = frameSnapshotPositionMs
        if (!frameFadeSpecCached) {
            container.getLocationOnScreen(tmpContainerLoc)
        }
        overlayView.getLocationOnScreen(tmpOverlayLoc)
        val canvasOffsetX = (tmpContainerLoc[0] - tmpOverlayLoc[0]).toFloat()
        val canvasOffsetY = (tmpContainerLoc[1] - tmpOverlayLoc[1]).toFloat()

        var totalDraws = 0
        for (i in glowingRowsScratch.indices) {
            val row = glowingRowsScratch[i]
            if (!row.flexbox.isAttachedToWindow) continue
            val masks = row.masks.ifEmpty { readFlexboxMasksPooled(row.flexbox) }
            totalDraws += hdrRenderer.drawFlexboxHdrOverlays(
                canvas = canvas,
                container = container,
                flexbox = row.flexbox,
                flexboxMasks = masks,
                foregroundWordViews = row.wordViews,
                cjkStatesByView = row.cjkStates,
                positionMs = positionMs,
                hdrRatio = hdrRatio,
                verticalFadeSpec = fadeSpec,
                occluderRectsInContainer = occluders,
                canvasOffsetX = canvasOffsetX,
                canvasOffsetY = canvasOffsetY,
                extraAlphaMultiplier = row.hdrAlphaMultiplier,
            )
        }
        frameSnapshotValid = false
        frameFadeSpecCached = false
        overlayInvalidatedThisFrame = false
        lastOverlayHadDraws = totalDraws > 0
        if (totalDraws > 0 && AppleProviderEnvironment.diagnosticsEnabled &&
            hdrOverlayHitLogged.compareAndSet(false, true)
        ) {
            ProviderLogger.diagnostic(
                "Apple Music 歌词高光 HDR 首次叠绘命中: draws=$totalDraws, hdrRatio=${"%.2f".format(hdrRatio)}",
            )
        }
    }

    private fun hasAnyNativeGlowingWord(wordViews: List<TextView>): Boolean {
        for (i in wordViews.indices) {
            val w = wordViews[i]
            if (w.visibility == View.VISIBLE &&
                w.alpha > 0.01f &&
                w.shadowRadius > 0.5f &&
                Color.alpha(w.shadowColor) > 1
            ) {
                return true
            }
        }
        return false
    }

    private fun syncOverlayHdrState(container: ViewGroup): Float {
        val shouldRequest = isLyricsHighlightHdrEnabled() && isLyricsPageVisibleFast(container)
        if (!shouldRequest) {
            return hdrWindowController.update(container, null, shouldRequestHdr = false)
        }
        if (lastBottomSheetSlideOffset < BOTTOM_SHEET_SETTLED_THRESHOLD) {
            return if (hdrWindowController.isOverlayAttached) {
                hdrWindowController.activeTargetRatio
            } else {
                1f
            }
        }
        container.getLocationOnScreen(tmpContainerLoc)
        tmpBoundsRect.set(
            tmpContainerLoc[0],
            tmpContainerLoc[1],
            tmpContainerLoc[0] + container.width,
            tmpContainerLoc[1] + container.height,
        )
        lastSyncedContainerW = container.width
        lastSyncedContainerH = container.height
        lastOverlaySyncElapsedMs = SystemClock.elapsedRealtime()
        return hdrWindowController.update(container, tmpBoundsRect, shouldRequestHdr = true)
    }

    private fun scheduleNextFrame() {
        if (frameLoopScheduled || !activeLyricsVisible) return
        if (!isCompleteCjkHighlightEnabled() && !isLyricsHighlightHdrEnabled()) return
        frameLoopScheduled = true
        runCatching {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }.onFailure {
            frameLoopScheduled = false
        }
    }

    private fun cancelFrameLoop() {
        if (!frameLoopScheduled) return
        frameLoopScheduled = false
        runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
    }

    private fun onChoreographerFrame() {
        glowingRowsScratch.clear()
        resetMaskPools()
        frameSnapshotValid = false
        frameFadeSpecCached = false
        overlayInvalidatedThisFrame = false

        val cjkEnabled = isCompleteCjkHighlightEnabled()
        val hdrEnabled = isLyricsHighlightHdrEnabled()
        if (!cjkEnabled && !hdrEnabled) {
            resetAllCjkHighlightState()
            if (hdrWindowController.isOverlayAttached) {
                lastOverlayHadDraws = false
                hdrWindowController.release()
            }
            return
        }
        val container = lyricsContainerRef?.get()
        val recycler = lyricsRecyclerRef?.get()
        if (container == null || recycler == null || !isLyricsPageVisibleFast(container)) {
            resetAllCjkHighlightState()
            if (hdrWindowController.isOverlayAttached) {
                lastOverlayHadDraws = false
                hdrWindowController.release()
            }
            return
        }

        val songId = currentSongId()
        if (songId != lastObservedSongId) {
            lastObservedSongId = songId
            resetAllCjkHighlightState()
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val shadowRadiusPx = CjkLyricsHighlightPolicy.GLOW_RADIUS_DP *
            container.resources.displayMetrics.density

        val scrollState = blurHooks().appleLyricsRecyclerScrollState(recycler)
        val adapter = blurHooks().appleRecyclerAdapter(recycler) ?: run {
            resetAllCjkHighlightState()
            if (hdrEnabled && hdrWindowController.isOverlayAttached && lastOverlayHadDraws) {
                frameSnapshotValid = true
                hdrWindowController.invalidateOverlay()
            }
            return
        }
        blurHooks().fillAppleLyricsActiveAdapterPositions(adapter, activePositionsScratch)
        val activePositions: Set<Int> = activePositionsScratch
        if (activePositions != lastActiveAdapterPositions) {
            val copiedActive = if (activePositions.isEmpty()) {
                emptySet()
            } else {
                LinkedHashSet(activePositions)
            }
            outgoingAdapterPositions = resolveOutgoingPositions(
                previousActive = lastActiveAdapterPositions,
                currentActive = copiedActive,
                previousOutgoing = outgoingAdapterPositions,
            )
            lastActiveAdapterPositions = copiedActive
        }
        var blurSuspendedForScroll = scrollState != AppleLyricsBlurHooks.APPLE_LYRICS_SCROLL_STATE_IDLE
        val blurOutgoingPositions = blurHooks().blurState.withExistingRuntimeState(recycler) { state ->
            if (state.suspendedForScroll) blurSuspendedForScroll = true
            state.pendingOutgoingPositions
        }.orEmpty()

        val positionMs = resolveSmoothPlaybackPositionMs()
        if (cjkEnabled && (!positionMs.isFinite() || positionMs < 0.0)) {
            logCjkDiagOnce("pos_invalid|$songId") {
                "Apple Music CJK 高光等待播放位置: songId=$songId, playing=${playbackHooks().isPlaying()}"
            }
            if (playbackHooks().isPlaying() || activePositions.isNotEmpty()) scheduleNextFrame()
            return
        }

        val hdrAttached = hdrEnabled && hdrWindowController.isOverlayAttached
        val hdrRatio = if (hdrAttached) hdrWindowController.activeTargetRatio else 1f
        val hdrActive = hdrAttached && hdrRatio > CjkLyricsHighlightPolicy.HDR_HEADROOM_EPSILON

        touchedViewsScratch.clear()
        visibleAdapterPositionsScratch.clear()
        var anySettlingRow = false

        for (i in 0 until recycler.childCount) {
            val rowView = recycler.getChildAt(i) ?: continue
            val rowVisible = rowView.visibility == View.VISIBLE
            val adapterPos = if (rowVisible) {
                blurHooks().appleLyricsChildAdapterPosition(recycler, rowView)
            } else {
                -1
            }
            if (adapterPos >= 0) {
                visibleAdapterPositionsScratch.add(adapterPos)
            }
            val isKnownOutgoing = adapterPos >= 0 &&
                (adapterPos in outgoingAdapterPositions || adapterPos in blurOutgoingPositions)
            val isRowActive = resolveRowActiveForHighlight(
                rowVisible = rowVisible,
                isKnownOutgoing = isKnownOutgoing,
                adapterPos = adapterPos,
                activePositions = activePositions,
                blurSuspendedForScroll = blurSuspendedForScroll,
                isRowActivelyBlurred = { isRowActivelyBlurred(rowView) },
            )

            if (!isRowActive) {
                // 非活跃远距模糊行快路径早退：无计划/无受控高光/无退场补间，且 HDR 已完全衰减或未开启时，
                // 跳过 findViewById 与全部词视图可见性扫描，避免 120Hz 每帧白扫 6-7 个非活跃行。
                val cachedFlexbox = flexboxByRowCache[rowView]?.get()
                    ?.takeIf { it.isAttachedToWindow && it.parent != null }
                if (cachedFlexbox == null) continue
                val hasPendingCjk = cjkEnabled && (
                    linePlanCache[cachedFlexbox]?.plan != null ||
                        activeCjkStatesByFlexbox[cachedFlexbox] != null ||
                        settlingRowsByFlexbox[cachedFlexbox] != null
                    )
                val blurAtten = if (hdrActive && rowVisible && rowView.alpha > 0.01f) {
                    resolveRowHdrBlurAttenuation(rowView)
                } else {
                    0f
                }
                if (!hasPendingCjk) {
                    if (blurAtten <= 0.01f) continue
                    val wordViews = collectForegroundWordViews(cachedFlexbox)
                    if (wordViews.isNotEmpty() && hasAnyNativeGlowingWord(wordViews)) {
                        glowingRowsScratch.add(
                            GlowingRowSnapshot(cachedFlexbox, wordViews, null, blurAtten),
                        )
                    }
                    continue
                }
                val wordViews = if (rowVisible) collectForegroundWordViews(cachedFlexbox) else emptyList()
                val flexbox = cachedFlexbox
                val observedSwitchPosMs = if (cjkEnabled && positionMs.isFinite() && positionMs >= 0.0) {
                    outgoingSwitchPosByFlexbox[flexbox] ?: positionMs.also {
                        outgoingSwitchPosByFlexbox[flexbox] = it
                    }
                } else {
                    Double.NaN
                }
                if (cjkEnabled && wordViews.isNotEmpty()) {
                    // Apple Music 会提前 480–750ms（suggestedLineOffset）把当前行移出 activePositions 并启动
                    // kka.g0（startDelay=50ms, duration=350ms, xq4.j）整行缩回：
                    // - 若已缓存的 LineHighlightPlan 终点与实测切句同步（<= observedSwitchPosMs + 450ms），
                    //   直接平滑跑完原计划（零跳变且保持 HDR 空间渐变连贯）；
                    // - 若原计划明显晚于切句（如进间奏、曲末、双行重叠合唱或提前移出），无缝交接给
                    //   kka.g0 同款 50ms+350ms xq4.j 切句回落，绝不拖到切句之后才缩回。
                    val continuedStates = continueOutgoingPlanIfActive(
                        flexbox = flexbox,
                        wordViews = wordViews,
                        songId = songId,
                        adapterPos = adapterPos,
                        positionMs = positionMs,
                        observedSwitchPosMs = observedSwitchPosMs,
                        shadowRadiusPx = shadowRadiusPx,
                    )
                    if (continuedStates != null) {
                        anySettlingRow = true
                        if (blurAtten > 0.01f) {
                            glowingRowsScratch.add(
                                GlowingRowSnapshot(flexbox, wordViews, continuedStates, blurAtten),
                            )
                        }
                        continue
                    }
                }
                if (cjkEnabled && activeCjkStatesByFlexbox[flexbox] != null) {
                    activeCjkStatesByFlexbox.remove(flexbox)
                }
                var addedOutgoingHdr = false
                if (cjkEnabled && wordViews.isNotEmpty() &&
                    (settlingRowsByFlexbox[flexbox] != null || hasVisibleResidualTransformOrGlow(wordViews))
                ) {
                    val stillSettling = advanceOrStartSettlingRow(
                        flexbox = flexbox,
                        wordViews = wordViews,
                        songId = songId,
                        adapterPos = adapterPos,
                        nowElapsedMs = nowElapsed,
                        shadowRadiusPx = shadowRadiusPx,
                        syncToLineSwitch = isKnownOutgoing,
                    )
                    if (stillSettling) {
                        anySettlingRow = true
                        if (blurAtten > 0.01f && hasAnyNativeGlowingWord(wordViews)) {
                            glowingRowsScratch.add(GlowingRowSnapshot(flexbox, wordViews, null, blurAtten))
                            addedOutgoingHdr = true
                        }
                    }
                }
                if (!addedOutgoingHdr && blurAtten > 0.01f && wordViews.isNotEmpty() &&
                    hasAnyNativeGlowingWord(wordViews)
                ) {
                    glowingRowsScratch.add(GlowingRowSnapshot(flexbox, wordViews, null, blurAtten))
                }
                continue
            }

            val flexbox = findKaraokeLineFlexbox(rowView) ?: continue
            outgoingSwitchPosByFlexbox.remove(flexbox)
            val wordViews = if (rowVisible) collectForegroundWordViews(flexbox) else emptyList()

            if (wordViews.isEmpty()) {
                if (cjkEnabled) {
                    activeCjkStatesByFlexbox.remove(flexbox)
                    settlingRowsByFlexbox.remove(flexbox)
                }
                continue
            }

            var rowCjkStates: Map<View, AppleLyricsCjkHighlightEngine.SlotFrameState>? = null
            if (cjkEnabled) {
                val plan = resolveOrBuildLinePlan(
                    adapter = adapter,
                    adapterPos = adapterPos,
                    flexbox = flexbox,
                    wordViews = wordViews,
                    positionMs = positionMs,
                )
                if (plan == null) {
                    // 临时重绑/重排导致 layout 暂未就绪的 1 帧内，保住当前受控词状态或继续既有回落，绝不 1 帧硬切。
                    if (settlingRowsByFlexbox[flexbox] != null) {
                        if (advanceOrStartSettlingRow(
                                flexbox = flexbox,
                                wordViews = wordViews,
                                songId = songId,
                                adapterPos = adapterPos,
                                nowElapsedMs = nowElapsed,
                                shadowRadiusPx = shadowRadiusPx,
                            )
                        ) {
                            anySettlingRow = true
                        }
                    } else if (hasManagedCjkView(wordViews)) {
                        for (wi in wordViews.indices) {
                            val v = wordViews[wi]
                            if (v in managedCjkViews) touchedViewsScratch.add(v)
                        }
                        rowCjkStates = activeCjkStatesByFlexbox[flexbox]
                    } else {
                        activeCjkStatesByFlexbox.remove(flexbox)
                    }
                } else {
                    val eval = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, positionMs)
                    if (!eval.anyActiveTransformOrGlow) {
                        if (activeCjkStatesByFlexbox[flexbox] != null) {
                            activeCjkStatesByFlexbox.remove(flexbox)
                        }
                        if (settlingRowsByFlexbox[flexbox] != null || hasVisibleResidualTransformOrGlow(wordViews)) {
                            if (advanceOrStartSettlingRow(
                                    flexbox = flexbox,
                                    wordViews = wordViews,
                                    songId = songId,
                                    adapterPos = adapterPos,
                                    nowElapsedMs = nowElapsed,
                                    shadowRadiusPx = shadowRadiusPx,
                                )
                            ) {
                                anySettlingRow = true
                            }
                        }
                    } else {
                        settlingRowsByFlexbox.remove(flexbox)
                        val stateMap = applyLineEvaluationToWordViews(
                            eval = eval,
                            wordViews = wordViews,
                            shadowRadiusPx = shadowRadiusPx,
                            flexbox = flexbox,
                        )
                        if (stateMap != null && stateMap.isNotEmpty()) {
                            rowCjkStates = stateMap
                            if (AppleProviderEnvironment.diagnosticsEnabled &&
                                cjkHighlightHitLogged.compareAndSet(false, true)
                            ) {
                                ProviderLogger.diagnostic(
                                    "Apple Music 补全 CJK 歌词高光首次命中: lang=${plan.language}, " +
                                        "activeSlots=${stateMap.size}, pos=${positionMs.toLong()}ms",
                                )
                            }
                        }
                    }
                }
            }

            val blurAtten = resolveRowHdrBlurAttenuation(rowView)
            if (hdrActive && rowView.alpha > 0.01f && blurAtten > 0.01f) {
                val hasGlow = (rowCjkStates != null && rowCjkStates.isNotEmpty()) ||
                    hasAnyNativeGlowingWord(wordViews)
                if (hasGlow) {
                    glowingRowsScratch.add(GlowingRowSnapshot(flexbox, wordViews, rowCjkStates, blurAtten))
                }
            }
        }

        if (outgoingAdapterPositions.isNotEmpty()) {
            outgoingAdapterPositions = outgoingAdapterPositions.filterTo(LinkedHashSet()) { pos ->
                pos in visibleAdapterPositionsScratch
            }
        }

        // 回收本帧不再处于高光/避让/回落状态的词视图，确保零残留缩放或偏移。
        cleanupUntouchedManagedCjkViews()

        // 仅在存在发光词且视觉状态真实变化（或上一帧有绘制需清屏 1 帧）时触发同帧 HDR 子窗口重绘，
        // 避免长音峰值平台期无变化时仍以 120Hz 刷全屏 FP16 HDR 表面与宿主争抢 GPU/RenderThread。
        if (hdrActive) {
            if (glowingRowsScratch.isNotEmpty()) {
                val fadeSpec = readAlphaGradientFadeSpec(container)
                val occluders = collectContainerOccluderRects(container)
                val layoutFadeSig = computeContainerLayoutAndFadeSignature(
                    container = container,
                    rows = glowingRowsScratch,
                    fadeSpec = fadeSpec,
                    occluderRects = occluders,
                )
                lastLayoutFadeSignature = layoutFadeSig
                val sig = computeHdrOverlaySignature(
                    rows = glowingRowsScratch,
                    positionMs = positionMs,
                    hdrRatio = hdrRatio,
                    layoutFadeSig = layoutFadeSig,
                )
                if (!lastOverlayHadDraws || sig != lastOverlaySignature) {
                    lastOverlaySignature = sig
                    frameFadeSpecCached = true
                    frameSnapshotValid = true
                    frameSnapshotPositionMs = positionMs
                    overlayInvalidatedThisFrame = true
                    hdrWindowController.invalidateOverlay()
                }
            } else if (lastOverlayHadDraws) {
                lastOverlaySignature = 0L
                lastLayoutFadeSignature = 0L
                frameSnapshotValid = true
                frameSnapshotPositionMs = positionMs
                overlayInvalidatedThisFrame = true
                hdrWindowController.invalidateOverlay()
            } else {
                lastOverlaySignature = 0L
                lastLayoutFadeSignature = 0L
            }
        } else if (hdrAttached && lastOverlayHadDraws) {
            lastOverlaySignature = 0L
            lastLayoutFadeSignature = 0L
            frameSnapshotValid = true
            frameSnapshotPositionMs = positionMs
            glowingRowsScratch.clear()
            overlayInvalidatedThisFrame = true
            hdrWindowController.invalidateOverlay()
        } else {
            lastOverlaySignature = 0L
            lastLayoutFadeSignature = 0L
        }

        val positionRecentlyAdvanced = lastPositionProgressElapsedMs > 0L &&
            nowElapsed - lastPositionProgressElapsedMs < POSITION_IDLE_TIMEOUT_MS
        val scrollingWithEffects =
            scrollState != AppleLyricsBlurHooks.APPLE_LYRICS_SCROLL_STATE_IDLE &&
                (cjkEnabled || hdrActive)
        if (playbackHooks().isPlaying() || positionRecentlyAdvanced || anySettlingRow || scrollingWithEffects) {
            scheduleNextFrame()
        }
    }

    private fun continueOutgoingPlanIfActive(
        flexbox: ViewGroup,
        wordViews: List<TextView>,
        songId: String?,
        adapterPos: Int,
        positionMs: Double,
        observedSwitchPosMs: Double,
        shadowRadiusPx: Float,
    ): Map<View, AppleLyricsCjkHighlightEngine.SlotFrameState>? {
        if (settlingRowsByFlexbox[flexbox] != null) return null
        if (!positionMs.isFinite() || positionMs < 0.0) return null
        val cached = linePlanCache[flexbox] ?: return null
        if (cached.songId != songId) return null
        if (adapterPos >= 0 && cached.adapterPos >= 0 && cached.adapterPos != adapterPos &&
            !hasManagedCjkView(wordViews)
        ) {
            return null
        }
        val plan = cached.plan ?: return null
        if (plan.slots.size != wordViews.size) return null
        // 若该行已实际退出活跃且静态计划终点仍明显晚于 kka.g0 缩回完成时刻（如进间奏、曲末、重叠句），
        // 交由 advanceOrStartSettlingRow(syncToLineSwitch=true) 与原生 50ms+350ms xq4.j 同帧收拢。
        if (observedSwitchPosMs.isFinite() &&
            plan.lastEndMs > observedSwitchPosMs + OUTGOING_PLAN_SYNC_TOLERANCE_MS
        ) {
            return null
        }
        val eval = AppleLyricsCjkHighlightEngine.evaluateLineFrame(plan, positionMs)
        if (!eval.anyActiveTransformOrGlow) return null
        return applyLineEvaluationToWordViews(
            eval = eval,
            wordViews = wordViews,
            shadowRadiusPx = shadowRadiusPx,
            flexbox = flexbox,
        )
    }

    private fun applyLineEvaluationToWordViews(
        eval: AppleLyricsCjkHighlightEngine.LineFrameEvaluation,
        wordViews: List<TextView>,
        shadowRadiusPx: Float,
        flexbox: ViewGroup,
    ): Map<View, AppleLyricsCjkHighlightEngine.SlotFrameState>? {
        val stateMap = activeCjkStatesByFlexbox[flexbox]?.also { it.clear() }
            ?: IdentityHashMap<View, AppleLyricsCjkHighlightEngine.SlotFrameState>()
        for (slotIdx in eval.slots.indices) {
            val st = eval.slots[slotIdx] ?: continue
            val view = wordViews.getOrNull(slotIdx) ?: continue
            if (st.emphasizedCjk) {
                val smoothFlags = Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG
                if ((view.paintFlags and smoothFlags) != smoothFlags) {
                    view.paintFlags = view.paintFlags or smoothFlags
                }
                val targetPivotX = view.width * 0.5f
                if (abs(view.pivotX - targetPivotX) > PIVOT_DELTA_EPSILON) {
                    view.pivotX = targetPivotX
                }
                val lastBaseline = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    view.lastBaselineToBottomHeight
                } else {
                    0
                }
                val targetPivotY = (view.height - lastBaseline).toFloat().coerceAtLeast(0f)
                if (abs(view.pivotY - targetPivotY) > PIVOT_DELTA_EPSILON) {
                    view.pivotY = targetPivotY
                }
                if (abs(view.scaleX - st.scale) > SCALE_DELTA_EPSILON) {
                    view.scaleX = st.scale
                }
                if (abs(view.scaleY - st.scale) > SCALE_DELTA_EPSILON) {
                    view.scaleY = st.scale
                }
                if (abs(view.translationX - st.translationX) > TRANSLATION_DELTA_EPSILON) {
                    view.translationX = st.translationX
                }
                val quantizedGlowAlpha = quantizeGlowAlpha(st.glowAlpha)
                val targetShadowRadius = if (quantizedGlowAlpha > 0) shadowRadiusPx else 0f
                val targetShadowColor = if (quantizedGlowAlpha > 0) {
                    Color.argb(quantizedGlowAlpha, 255, 255, 255)
                } else {
                    0
                }
                if (view.shadowColor != targetShadowColor ||
                    abs(view.shadowRadius - targetShadowRadius) > SHADOW_RADIUS_DELTA_EPSILON
                ) {
                    view.setShadowLayer(targetShadowRadius, 0f, 0f, targetShadowColor)
                }
                stateMap[view] = st
                managedCjkViews.add(view)
                touchedViewsScratch.add(view)
            } else if (view.scaleX == 1f && view.scaleY == 1f) {
                // 非强化同行邻字仅做水平弹性避让，不碰可能正在原生发光的英文词缩放与阴影。
                if (abs(view.translationX - st.translationX) > TRANSLATION_DELTA_EPSILON) {
                    view.translationX = st.translationX
                }
                managedCjkViews.add(view)
                touchedViewsScratch.add(view)
            }
        }
        return if (stateMap.isNotEmpty()) {
            activeCjkStatesByFlexbox[flexbox] = stateMap
            stateMap
        } else {
            activeCjkStatesByFlexbox.remove(flexbox)
            null
        }
    }

    private fun hasManagedCjkView(wordViews: List<TextView>): Boolean {
        for (i in wordViews.indices) {
            if (wordViews[i] in managedCjkViews) return true
        }
        return false
    }

    private fun hasVisibleResidualTransformOrGlow(wordViews: List<TextView>): Boolean {
        for (i in wordViews.indices) {
            val view = wordViews[i]
            if (view !in managedCjkViews) continue
            val glowAlpha = if (view.shadowRadius > SHADOW_RADIUS_DELTA_EPSILON) {
                Color.alpha(view.shadowColor)
            } else {
                0
            }
            if (abs(view.scaleX - 1f) > SCALE_SNAP_GUARD_EPSILON ||
                abs(view.translationX) > TRANSLATION_SNAP_GUARD_EPSILON ||
                glowAlpha > GLOW_SNAP_GUARD_ALPHA
            ) {
                return true
            }
        }
        return false
    }

    private fun advanceOrStartSettlingRow(
        flexbox: ViewGroup,
        wordViews: List<TextView>,
        songId: String?,
        adapterPos: Int,
        nowElapsedMs: Long,
        shadowRadiusPx: Float,
        syncToLineSwitch: Boolean = false,
    ): Boolean {
        var settling = settlingRowsByFlexbox[flexbox]
        if (settling != null && (settling.songId != songId || settling.adapterPos != adapterPos)) {
            // ViewHolder 已被复用到另一行或另一首歌，立即废弃旧回落状态，防止跨行串动画。
            settlingRowsByFlexbox.remove(flexbox)
            settling = null
        }
        if (settling == null) {
            val entries = ArrayList<SettlingViewEntry>(wordViews.size)
            var maxScaleDelta = 0f
            for (i in wordViews.indices) {
                val view = wordViews[i]
                if (view !in managedCjkViews) continue
                val sc = view.scaleX
                val tx = view.translationX
                val glowAlpha = if (view.shadowRadius > SHADOW_RADIUS_DELTA_EPSILON) {
                    Color.alpha(view.shadowColor)
                } else {
                    0
                }
                val scaleDelta = abs(sc - 1f)
                if (scaleDelta <= SCALE_DELTA_EPSILON &&
                    abs(tx) <= TRANSLATION_DELTA_EPSILON &&
                    glowAlpha <= 0
                ) {
                    continue
                }
                if (scaleDelta > maxScaleDelta) maxScaleDelta = scaleDelta
                entries.add(
                    SettlingViewEntry(
                        viewRef = WeakReference(view),
                        startScale = sc,
                        startTranslationX = tx,
                        startGlowAlpha = glowAlpha,
                    ),
                )
            }
            if (entries.isEmpty()) return false
            settling = if (syncToLineSwitch) {
                // 二阶实测退场接管在 onChoreographerFrame 观测到行离开 activePositions 时触发，
                // 此时距 kka.g0 启动已过 1–2 帧，不再额外叠 50ms 延迟以免在句末制造短暂停顿。
                SettlingRowState(
                    songId = songId,
                    adapterPos = adapterPos,
                    startElapsedMs = nowElapsedMs,
                    startDelayMs = 0L,
                    scaleDurationMs = APPLE_LINE_SCALE_DOWN_DURATION_MS.toLong(),
                    glowDurationMs = APPLE_LINE_SCALE_DOWN_DURATION_MS.toLong(),
                    useSwitchCurve = true,
                    entries = entries,
                )
            } else {
                SettlingRowState(
                    songId = songId,
                    adapterPos = adapterPos,
                    startElapsedMs = nowElapsedMs,
                    startDelayMs = 0L,
                    scaleDurationMs = resolveOutgoingScaleSettleDurationMs(maxScaleDelta),
                    glowDurationMs = OUTGOING_GLOW_SETTLE_DURATION_MS,
                    useSwitchCurve = false,
                    entries = entries,
                )
            }
            settlingRowsByFlexbox[flexbox] = settling
        }

        val elapsed = (nowElapsedMs - settling.startElapsedMs).coerceAtLeast(0L)
        val scaleFactor = if (settling.useSwitchCurve) {
            evaluateSwitchSettleFactor(elapsed, settling.startDelayMs, settling.scaleDurationMs)
        } else {
            evaluateOutgoingSettleFactor(elapsed, settling.scaleDurationMs)
        }
        val glowFactor = if (settling.useSwitchCurve) {
            evaluateSwitchSettleFactor(elapsed, settling.startDelayMs, settling.glowDurationMs)
        } else {
            evaluateOutgoingSettleFactor(elapsed, settling.glowDurationMs)
        }
        if (scaleFactor <= SETTLE_COMPLETE_EPSILON && glowFactor <= SETTLE_COMPLETE_EPSILON) {
            settlingRowsByFlexbox.remove(flexbox)
            for (i in settling.entries.indices) {
                val view = settling.entries[i].viewRef.get() ?: continue
                resetSingleCjkView(view)
                managedCjkViews.remove(view)
            }
            return false
        }

        var anyApplied = false
        for (i in settling.entries.indices) {
            val entry = settling.entries[i]
            val view = entry.viewRef.get() ?: continue
            if (!view.isAttachedToWindow) continue
            val targetScale = 1f + (entry.startScale - 1f) * scaleFactor
            if (abs(view.scaleX - targetScale) > SCALE_DELTA_EPSILON) {
                view.scaleX = targetScale
            }
            if (abs(view.scaleY - targetScale) > SCALE_DELTA_EPSILON) {
                view.scaleY = targetScale
            }
            val targetTx = entry.startTranslationX * scaleFactor
            if (abs(view.translationX - targetTx) > TRANSLATION_DELTA_EPSILON) {
                view.translationX = targetTx
            }
            if (entry.startGlowAlpha > 0) {
                val quantizedGlow = quantizeGlowAlpha((entry.startGlowAlpha * glowFactor).toInt())
                val targetShadowRadius = if (quantizedGlow > 0) shadowRadiusPx else 0f
                val targetShadowColor = if (quantizedGlow > 0) {
                    Color.argb(quantizedGlow, 255, 255, 255)
                } else {
                    0
                }
                if (view.shadowColor != targetShadowColor ||
                    abs(view.shadowRadius - targetShadowRadius) > SHADOW_RADIUS_DELTA_EPSILON
                ) {
                    view.setShadowLayer(targetShadowRadius, 0f, 0f, targetShadowColor)
                }
            }
            touchedViewsScratch.add(view)
            anyApplied = true
        }
        if (!anyApplied) {
            settlingRowsByFlexbox.remove(flexbox)
        }
        return anyApplied
    }

    private fun cleanupUntouchedManagedCjkViews() {
        if (managedCjkViews.isNotEmpty()) {
            toResetScratch.clear()
            for (view in managedCjkViews) {
                if (view !in touchedViewsScratch) {
                    toResetScratch.add(view)
                }
            }
            for (i in toResetScratch.indices) {
                val view = toResetScratch[i]
                if (AppleProviderEnvironment.diagnosticsEnabled) {
                    val glowAlpha = if (view.shadowRadius > SHADOW_RADIUS_DELTA_EPSILON) {
                        Color.alpha(view.shadowColor)
                    } else {
                        0
                    }
                    if (abs(view.scaleX - 1f) > 0.02f || glowAlpha > 8) {
                        ProviderLogger.diagnostic(
                            "Apple Music CJK 高光兜底清理残余变换: scale=${"%.3f".format(view.scaleX)}, " +
                                "tx=${"%.1f".format(view.translationX)}, glow=$glowAlpha, " +
                                "active=$lastActiveAdapterPositions, outgoing=$outgoingAdapterPositions",
                        )
                    }
                }
                resetSingleCjkView(view)
                managedCjkViews.remove(view)
            }
            toResetScratch.clear()
        }
        touchedViewsScratch.clear()
    }

    private fun resetAllCjkHighlightState() {
        resetAllManagedCjkViews()
        cjkKaraokeFillHooks.reset()
        activeCjkStatesByFlexbox.clear()
        settlingRowsByFlexbox.clear()
        outgoingSwitchPosByFlexbox.clear()
        cachedSongLyricsIndex = null
        lastOverlaySignature = 0L
        lastLayoutFadeSignature = 0L
        overlayInvalidatedThisFrame = false
        frameFadeSpecCached = false
        lastActiveAdapterPositions = emptySet()
        outgoingAdapterPositions = emptySet()
    }

    private fun resetAllManagedCjkViews() {
        if (managedCjkViews.isEmpty()) return
        toResetScratch.clear()
        toResetScratch.addAll(managedCjkViews)
        managedCjkViews.clear()
        for (i in toResetScratch.indices) {
            resetSingleCjkView(toResetScratch[i])
        }
        toResetScratch.clear()
    }

    private fun resetSingleCjkView(view: TextView) {
        if (view.scaleX != 1f) view.scaleX = 1f
        if (view.scaleY != 1f) view.scaleY = 1f
        if (view.translationX != 0f) view.translationX = 0f
        if (view.shadowRadius != 0f || view.shadowColor != 0) {
            view.setShadowLayer(0f, 0f, 0f, 0)
        }
    }

    private fun resolveSmoothPlaybackPositionMs(): Double {
        val rawPos = playbackHooks().currentPositionMs()
        val playing = playbackHooks().isPlaying()
        val nowElapsed = SystemClock.elapsedRealtime()
        if (rawPos == null || rawPos < 0L) {
            return if (lastFramePositionMs.isFinite()) lastFramePositionMs else -1.0
        }
        val advanced = clockAnchorPositionMs >= 0L && rawPos != clockAnchorPositionMs
        if (advanced) {
            lastPositionProgressElapsedMs = nowElapsed
        }
        if (!playing && !advanced) {
            clockAnchorPositionMs = rawPos
            clockAnchorElapsedMs = nowElapsed
            lastFramePositionMs = rawPos.toDouble()
            return lastFramePositionMs
        }
        if (clockAnchorPositionMs < 0L || rawPos != clockAnchorPositionMs) {
            clockAnchorPositionMs = rawPos
            clockAnchorElapsedMs = nowElapsed
        }
        val extrapolated = clockAnchorPositionMs + (nowElapsed - clockAnchorElapsedMs).coerceIn(0L, 400L)
        lastFramePositionMs = extrapolated.toDouble()
        return lastFramePositionMs
    }

    private fun resolveOrBuildLinePlan(
        adapter: Any,
        adapterPos: Int,
        flexbox: ViewGroup,
        wordViews: List<TextView>,
        positionMs: Double,
    ): AppleLyricsCjkHighlightEngine.LineHighlightPlan? {
        val width = flexbox.width
        if (width <= 0) return null
        val songId = currentSongId()
        var sig = wordViews.size * 31 + flexbox.childCount * 13 + flexbox.paddingLeft * 17 + flexbox.paddingRight
        for (v in wordViews) {
            sig = sig * 31 + v.left + v.top * 7 + (v.layout?.text?.length ?: 0)
        }
        val cached = linePlanCache[flexbox]
        if (cached != null &&
            cached.songId == songId &&
            cached.adapterPos == adapterPos &&
            cached.width == width &&
            cached.childSignature == sig
        ) {
            return cached.plan
        }

        val slots = ArrayList<AppleLyricsCjkHighlightEngine.WordViewSlot>(wordViews.size)
        for (idx in wordViews.indices) {
            val view = wordViews[idx]
            val text = view.layout?.text?.toString() ?: continue
            if (!computeRestPositionInAncestor(view, flexbox, tmpRestPos)) continue
            val left = tmpRestPos[0]
            val top = tmpRestPos[1]
            slots += AppleLyricsCjkHighlightEngine.WordViewSlot(
                slotIndex = idx,
                text = text,
                restLeft = left,
                restRight = left + view.width,
                restTop = top,
                restBottom = top + view.height,
            )
        }
        if (slots.size != wordViews.size) {
            // CustomTextView.setTextFuture 尚未完成布局时不写入 null 缓存，等待下一帧自然重试。
            return null
        }

        // 先做 CJK 语种早退判定：纯英文/拉丁/符号行立即负缓存，零原生反射开销。
        val combinedCore = buildString(slots.size * 2) {
            for (slot in slots) {
                val cleaned = AppleLyricsCjkHighlightEngine.cleanHtmlText(slot.text)
                append(AppleLyricsCjkHighlightEngine.extractCoreChars(cleaned))
            }
        }
        if (combinedCore.isEmpty() ||
            CjkLyricsHighlightPolicy.detectLineCjkLanguage(combinedCore) == null
        ) {
            linePlanCache[flexbox] = CachedLinePlan(songId, adapterPos, width, sig, null)
            return null
        }

        val resolved = resolveNativeTimedWordsForRow(
            adapter = adapter,
            adapterPos = adapterPos,
            slots = slots,
            positionMs = positionMs,
        )
        val matched = when (resolved) {
            is NativeWordResolution.Matched -> resolved
            NativeWordResolution.NoMatch -> {
                linePlanCache[flexbox] = CachedLinePlan(songId, adapterPos, width, sig, null)
                logCjkDiagOnce("native_miss|$songId|$adapterPos") {
                    val preview = slots.joinToString("") { it.text }.take(24)
                    "Apple Music CJK 高光未匹配原生逐字行: songId=$songId, adapterPos=$adapterPos, slots=${slots.size}, text=$preview"
                }
                return null
            }
            NativeWordResolution.LyricsNotReady -> return null
        }

        val isRtl = flexbox.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val plan = AppleLyricsCjkHighlightEngine.buildLinePlan(
            timedWords = matched.words,
            slots = slots,
            availableLeft = flexbox.paddingLeft.toFloat(),
            availableRight = (width - flexbox.paddingRight).toFloat(),
            isRtl = isRtl,
            leaveMs = matched.leaveMs,
            lineSwitchStartMs = matched.lineSwitchStartMs,
            lineSwitchEndMs = matched.lineSwitchEndMs,
            leaveLeadMs = APPLE_SWITCH_END_LEAD_MS,
        )
        linePlanCache[flexbox] = CachedLinePlan(songId, adapterPos, width, sig, plan)
        return plan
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

    private fun resolveLineAtMethod(lyricsClass: Class<*>, methodName: String): Method? {
        lineAtMethodCache[lyricsClass]?.let { return it }
        val resolved = generateSequence(lyricsClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.name == methodName &&
                    !Modifier.isStatic(method.modifiers) &&
                    method.parameterCount == 1 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            ?.apply { isAccessible = true }
        if (resolved != null) {
            lineAtMethodCache[lyricsClass] = resolved
        }
        return resolved
    }

    private fun resolveNativeTimedWordsForRow(
        adapter: Any,
        adapterPos: Int,
        slots: List<AppleLyricsCjkHighlightEngine.WordViewSlot>,
        positionMs: Double,
    ): NativeWordResolution {
        val lyrics = runCatching {
            AppleReflection.call(
                adapter,
                blurHooks().lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LYRICS_METHOD),
            )
        }.getOrNull() ?: return NativeWordResolution.LyricsNotReady
        val lineCount = runCatching {
            (AppleReflection.call(
                lyrics,
                blurHooks().lyricsAdapterMember(adapter, AppleMusicRuntimeMember.LYRICS_ADAPTER_LINE_COUNT_METHOD),
            ) as? Number)?.toInt()
        }.getOrNull() ?: return NativeWordResolution.LyricsNotReady
        if (lineCount <= 0) return NativeWordResolution.LyricsNotReady

        val targetRaw = slots.joinToString("") { it.text }
        val targetNormalized = normalizeForLineMatch(targetRaw)
        val targetCore = AppleLyricsCjkHighlightEngine.extractCoreChars(targetNormalized)
        if (targetNormalized.isEmpty() && targetCore.isEmpty()) return NativeWordResolution.NoMatch

        val lineAtMethodName = blurHooks().lyricsAdapterMember(
            adapter,
            AppleMusicRuntimeMember.LYRICS_ADAPTER_LINE_AT_METHOD,
        )
        val lineAtMethod = resolveLineAtMethod(lyrics.javaClass, lineAtMethodName)
            ?: return NativeWordResolution.LyricsNotReady
        val ptrGetMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD,
        )
        val wordsMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_WORDS_METHOD,
        )
        val vectorSizeMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_SIZE_METHOD,
        )
        val vectorGetMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_VECTOR_GET_METHOD,
        )
        val beginMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_BEGIN_METHOD,
        )
        val endMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_END_METHOD,
        )
        val textMethod = lyricsNativeTarget.runtimeMemberName(
            AppleMusicRuntimeMember.LYRICS_NATIVE_LINE_TEXT_METHOD,
        )

        val simplifyActive = AppleLyricTextTransform.isTransformEnabled()
        val lyricsIdentity = System.identityHashCode(lyrics)
        val index = cachedSongLyricsIndex?.takeIf {
            it.lyricsIdentity == lyricsIdentity &&
                it.lineCount == lineCount &&
                it.simplifyActive == simplifyActive
        } ?: CachedSongLyricsIndex(
            lyricsIdentity = lyricsIdentity,
            lineCount = lineCount,
            simplifyActive = simplifyActive,
            lines = arrayOfNulls(lineCount),
            parsedEmpty = BooleanArray(lineCount),
            begins = FloatArray(lineCount) { Float.NaN },
            ends = FloatArray(lineCount) { Float.NaN },
        ).also { cachedSongLyricsIndex = it }

        fun readNativeLine(idx: Int): Any? {
            if (idx !in 0 until lineCount) return null
            val ptr = runCatching { lineAtMethod.invoke(lyrics, idx) }.getOrNull() ?: return null
            return runCatching { AppleReflection.call(ptr, ptrGetMethod) }.getOrNull()
        }

        fun readLineBegin(idx: Int): Float? {
            if (idx !in 0 until lineCount) return null
            val cached = index.begins[idx]
            if (!cached.isNaN()) return cached
            val nativeLine = readNativeLine(idx) ?: return null
            val begin = runCatching { (AppleReflection.call(nativeLine, beginMethod) as? Number)?.toFloat() }.getOrNull()
            if (begin != null) index.begins[idx] = begin
            val end = runCatching { (AppleReflection.call(nativeLine, endMethod) as? Number)?.toFloat() }.getOrNull()
            if (end != null) index.ends[idx] = end
            return begin
        }

        fun getOrParseLine(idx: Int): CachedNativeLineData? {
            if (idx !in 0 until lineCount) return null
            index.lines[idx]?.let { return it }
            if (index.parsedEmpty[idx]) return null
            val nativeLine = readNativeLine(idx) ?: return null
            val wordVector = runCatching { AppleReflection.call(nativeLine, wordsMethod) }.getOrNull() ?: run {
                index.parsedEmpty[idx] = true
                return null
            }
            val size = runCatching {
                (AppleReflection.call(wordVector, vectorSizeMethod) as? Number)?.toInt()
            }.getOrNull() ?: run {
                index.parsedEmpty[idx] = true
                return null
            }
            if (size <= 0 || size > 512) {
                index.parsedEmpty[idx] = true
                return null
            }
            val cachedGet = resolveVectorGetMethod(wordVector.javaClass, vectorGetMethod) ?: return null

            val words = ArrayList<AppleLyricsCjkHighlightEngine.TimedWord>(size)
            val rawConcat = StringBuilder(size * 3)
            var cachedPtrGet: Method? = null
            var cachedText: Method? = null
            var cachedBegin: Method? = null
            var cachedEnd: Method? = null
            AppleLyricTextTransform.withRawReads {
                for (wi in 0 until size) {
                    val wp = try {
                        val arg: Any = if (cachedGet.takesLongIndex) wi.toLong() else wi
                        cachedGet.method.invoke(wordVector, arg)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val wNative = try {
                        val pm = cachedPtrGet
                            ?: NativeLyricsWordReflectionCache.zeroArgMethod(wp.javaClass, ptrGetMethod)
                                .also { cachedPtrGet = it }
                        if (pm != null) pm.invoke(wp) else wp
                    } catch (_: Throwable) {
                        wp
                    } ?: wp
                    val wordClass = wNative.javaClass
                    val cachedRaw = AppleNativeLyricTextCache.getRawOrMiss(
                        wNative,
                        AppleNativeLyricTextCache.SLOT_WORD_HTML,
                    )
                    val wText = if (cachedRaw !== AppleNativeLyricTextCache.MISS) {
                        (cachedRaw as? String).orEmpty()
                    } else {
                        try {
                            val tm = cachedText
                                ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, textMethod)
                                    .also { cachedText = it }
                            tm?.invoke(wNative) as? String
                        } catch (_: Throwable) {
                            null
                        }.orEmpty()
                    }
                    val wBegin = try {
                        val bm = cachedBegin
                            ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, beginMethod)
                                .also { cachedBegin = it }
                        (bm?.invoke(wNative) as? Number)?.toFloat()
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val wEnd = try {
                        val em = cachedEnd
                            ?: NativeLyricsWordReflectionCache.zeroArgMethod(wordClass, endMethod)
                                .also { cachedEnd = it }
                        (em?.invoke(wNative) as? Number)?.toFloat()
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val cleaned = AppleLyricsCjkHighlightEngine.cleanHtmlText(wText)
                    val nonWs = cleaned.filter { !it.isWhitespace() }
                    if (nonWs.isNotEmpty()) {
                        rawConcat.append(nonWs)
                    }
                    words += AppleLyricsCjkHighlightEngine.TimedWord(
                        text = cleaned,
                        beginMs = wBegin,
                        endMs = wEnd,
                        isWhitespace = nonWs.isEmpty(),
                    )
                }
            }
            val rawStr = rawConcat.toString()
            val normalized = normalizeForLineMatch(rawStr)
            val simplifiedRaw = if (simplifyActive) {
                AppleLyricTextTransform.transform(rawStr).orEmpty()
            } else {
                null
            }
            val simplifiedNormalized = simplifiedRaw?.let(::normalizeForLineMatch)
            val lineBegin = runCatching { (AppleReflection.call(nativeLine, beginMethod) as? Number)?.toFloat() }.getOrNull()
                ?: words.minOfOrNull { it.beginMs } ?: 0f
            val lineEnd = runCatching { (AppleReflection.call(nativeLine, endMethod) as? Number)?.toFloat() }.getOrNull()
                ?: words.maxOfOrNull { it.endMs }
            index.begins[idx] = lineBegin
            if (lineEnd != null) index.ends[idx] = lineEnd
            val parsed = CachedNativeLineData(
                lineIdx = idx,
                beginMs = lineBegin,
                endMs = lineEnd,
                words = words,
                normalizedText = normalized,
                simplifiedNormalizedText = simplifiedNormalized,
                coreText = AppleLyricsCjkHighlightEngine.extractCoreChars(normalized),
                simplifiedCoreText = simplifiedNormalized?.let(AppleLyricsCjkHighlightEngine::extractCoreChars),
            )
            index.lines[idx] = parsed
            return parsed
        }

        var distantExactFallback: NativeWordResolution.Matched? = null
        var distantExactFallbackIdx = -1
        var coreFallback: NativeWordResolution.Matched? = null
        var coreFallbackIdx = -1
        var lengthFallback: NativeWordResolution.Matched? = null
        var lengthFallbackIdx = -1

        fun isNearPlaybackPosition(parsed: CachedNativeLineData): Boolean {
            if (!positionMs.isFinite() || positionMs < 0.0) return true
            val end = parsed.endMs ?: parsed.beginMs
            return positionMs >= parsed.beginMs - 8_000.0 && positionMs <= end + 8_000.0
        }

        fun buildMatchedForLine(lineIdx: Int, parsed: CachedNativeLineData): NativeWordResolution.Matched {
            val nextLineBeginMs = readLineBegin(lineIdx + 1)
            return NativeWordResolution.Matched(
                words = parsed.words,
                leaveMs = resolveAppleLyricsLeaveMs(parsed.endMs, nextLineBeginMs),
                lineSwitchStartMs = resolveAppleLineSwitchFadeStartMs(parsed.endMs, nextLineBeginMs),
                lineSwitchEndMs = resolveAppleLineSwitchFadeEndMs(parsed.endMs, nextLineBeginMs),
            )
        }

        fun tryMatchLine(lineIdx: Int): NativeWordResolution.Matched? {
            val parsed = getOrParseLine(lineIdx) ?: return null
            val exactNormalized = targetNormalized.isNotEmpty() && (
                parsed.normalizedText == targetNormalized ||
                    parsed.simplifiedNormalizedText == targetNormalized
                )
            if (exactNormalized) {
                val matched = buildMatchedForLine(lineIdx, parsed)
                if (isNearPlaybackPosition(parsed)) {
                    index.lastMatchedLineIdx = lineIdx
                    return matched
                }
                if (distantExactFallback == null) {
                    distantExactFallback = matched
                    distantExactFallbackIdx = lineIdx
                }
                return null
            }
            if (targetCore.isNotEmpty()) {
                if (parsed.coreText == targetCore || parsed.simplifiedCoreText == targetCore) {
                    val matched = buildMatchedForLine(lineIdx, parsed)
                    if (isNearPlaybackPosition(parsed) &&
                        (lineIdx in (adapterPos - 2)..(adapterPos + 2) || lineIdx == index.lastMatchedLineIdx + 1)
                    ) {
                        index.lastMatchedLineIdx = lineIdx
                        return matched
                    }
                    if (coreFallback == null) {
                        coreFallback = matched
                        coreFallbackIdx = lineIdx
                    }
                } else if (lengthFallback == null &&
                    parsed.coreText.length == targetCore.length &&
                    lineIdx in (adapterPos - 1)..(adapterPos + 1) &&
                    isNearPlaybackPosition(parsed)
                ) {
                    lengthFallback = buildMatchedForLine(lineIdx, parsed)
                    lengthFallbackIdx = lineIdx
                }
            }
            return null
        }

        // 两阶段惰性探测：先试最可能命中的 1-4 个位置（上一命中行 +1、adapterPos、±1），
        // 95%+ 正常播放场景第 1 次探测即命中，彻底消除切句帧扫描整首歌 0 until lineCount 的反射尖峰。
        val visited = HashSet<Int>(16)
        fun probe(idx: Int): NativeWordResolution.Matched? {
            if (idx !in 0 until lineCount || !visited.add(idx)) return null
            return tryMatchLine(idx)
        }

        if (index.lastMatchedLineIdx >= 0) {
            probe(index.lastMatchedLineIdx + 1)?.let { return it }
            probe(index.lastMatchedLineIdx)?.let { return it }
        }
        probe(adapterPos)?.let { return it }
        probe(adapterPos - 1)?.let { return it }
        probe(adapterPos + 1)?.let { return it }

        // 仅在快速探测未命中时（例如多段间奏圆点造成偏移或用户大幅拖动进度条）再回退向后偏移与时间窗扫描。
        val maxBackOffset = (adapterPos - 24).coerceAtLeast(0)
        for (idx in (adapterPos - 2) downTo maxBackOffset) {
            probe(idx)?.let { return it }
        }
        if (positionMs.isFinite() && positionMs >= 0.0) {
            for (idx in 0 until lineCount) {
                if (idx in visited) continue
                val lineBegin = readLineBegin(idx) ?: continue
                val lineEnd = index.ends[idx].takeIf { !it.isNaN() } ?: continue
                if (positionMs >= lineBegin - 4_000.0 && positionMs <= lineEnd + 4_000.0) {
                    probe(idx)?.let { return it }
                }
            }
        }
        if (distantExactFallback != null) {
            index.lastMatchedLineIdx = distantExactFallbackIdx
            return distantExactFallback!!
        }
        if (coreFallback != null) {
            index.lastMatchedLineIdx = coreFallbackIdx
            return coreFallback!!
        }
        if (lengthFallback != null) {
            index.lastMatchedLineIdx = lengthFallbackIdx
            return lengthFallback!!
        }
        return NativeWordResolution.NoMatch
    }

    /**
     * 轻量计算容器几何、上下渐隐、浮动控件遮挡与发光行在容器内位移的 64-bit 指纹；
     * 供 `onChoreographerFrame` 与 `onAlphaGradientDispatchDrawAfter` 复用，不碰 `maskPools`。
     */
    private fun computeContainerLayoutAndFadeSignature(
        container: ViewGroup,
        rows: List<GlowingRowSnapshot>,
        fadeSpec: AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec?,
        occluderRects: List<RectF>,
    ): Long {
        var h = 1125899906842597L
        fun mix(v: Long) {
            h = h * 31L + v
        }
        mix(rows.size.toLong())
        container.getLocationOnScreen(tmpContainerLoc)
        mix(tmpContainerLoc[0].toLong())
        mix(tmpContainerLoc[1].toLong())
        mix(container.width.toLong())
        mix(container.height.toLong())
        if (fadeSpec != null) {
            mix(fadeSpec.paddingTop.toInt().toLong())
            mix(fadeSpec.paddingBottom.toInt().toLong())
            mix(fadeSpec.topFadePx.toLong())
            mix(fadeSpec.bottomFadePx.toLong())
            fadeSpec.topColors?.let { arr -> for (i in arr.indices) mix(arr[i].toLong()) }
            fadeSpec.topPositions?.let { arr -> for (i in arr.indices) mix((arr[i] * 1000f).toLong()) }
            fadeSpec.bottomColors?.let { arr -> for (i in arr.indices) mix(arr[i].toLong()) }
            fadeSpec.bottomPositions?.let { arr -> for (i in arr.indices) mix((arr[i] * 1000f).toLong()) }
        }
        mix(occluderRects.size.toLong())
        for (oi in occluderRects.indices) {
            val r = occluderRects[oi]
            mix(r.left.toInt().toLong())
            mix(r.top.toInt().toLong())
            mix(r.right.toInt().toLong())
            mix(r.bottom.toInt().toLong())
        }
        for (ri in rows.indices) {
            val row = rows[ri]
            val flexbox = row.flexbox
            if (!flexbox.isAttachedToWindow) continue
            mix(System.identityHashCode(flexbox).toLong())
            mix((row.hdrAlphaMultiplier * 255f).toLong())
            var cur: View = flexbox
            var depth = 0
            while (cur !== container && depth < 12) {
                mix(cur.left.toLong())
                mix(cur.top.toLong())
                mix((cur.translationX * 4f).toLong())
                mix((cur.translationY * 4f).toLong())
                mix((cur.scaleX * 1000f).toLong())
                mix((cur.scaleY * 1000f).toLong())
                mix((cur.alpha * 255f).toLong())
                cur = cur.parent as? View ?: break
                depth++
            }
        }
        return if (h == 0L) 1L else h
    }

    /**
     * 为当前帧待叠绘的 HDR 发光行计算轻量 64-bit 视觉指纹：
     * - 复用 [layoutFadeSig]（容器几何/淡出/遮挡/行位移）并叠加原生水平扫字遮罩、
     *   每个发光词的几何/缩放/阴影，以及处于入光/退光过渡期的 CJK 时间桶；
     * - 当长音词处于静止峰值平台期且原生扫字已完全覆盖时，指纹保持不变，直接跳过
     *   `invalidateOverlay()`，避免 120Hz 空刷全屏 FP16 HDR 表面。
     */
    private fun computeHdrOverlaySignature(
        rows: List<GlowingRowSnapshot>,
        positionMs: Double,
        hdrRatio: Float,
        layoutFadeSig: Long,
    ): Long {
        var h = layoutFadeSig
        fun mix(v: Long) {
            h = h * 31L + v
        }
        mix(hdrRatio.toRawBits().toLong())
        for (ri in rows.indices) {
            val row = rows[ri]
            val flexbox = row.flexbox
            if (!flexbox.isAttachedToWindow) continue
            val flexboxW = flexbox.width.toFloat()
            val masks = readFlexboxMasksPooled(flexbox)
            row.masks = masks
            val cjkStates = row.cjkStates
            val words = row.wordViews
            for (wi in words.indices) {
                val w = words[wi]
                val st = cjkStates?.get(w)
                val isCjk = st != null && st.emphasizedCjk
                if (!isCjk && (w.shadowRadius <= 0.5f || Color.alpha(w.shadowColor) <= 1)) continue
                mix(System.identityHashCode(w).toLong())
                mix(w.left.toLong())
                mix(w.top.toLong())
                mix((w.scaleX * 1000f).toLong())
                mix((w.translationX * 4f).toLong())
                mix((w.alpha * 255f).toLong())
                if (isCjk) {
                    val state = st!!
                    // 仅在入光或退光过渡窗口内混入帧级时间；峰值平台期不混入时间，允许稳态 0Hz 跳帧。
                    val inTransition = positionMs < (state.runBeginMs + CjkLyricsHighlightPolicy.HIGHLIGHT_RISE_MS + 16f) ||
                        positionMs >= (state.runFadeStartMs - 16f)
                    if (inTransition) {
                        mix((positionMs / 4.0).toLong())
                    }
                } else {
                    mix(w.shadowColor.toLong())
                    mix((w.shadowRadius * 10f).toLong())
                }
                // 仅按发光词自身所覆盖的遮罩亮度计入指纹：
                // - 羽化前沿正在扫过该发光词时（或无法定位布局时），混入对应遮罩数组以维持 120Hz 顺滑渐变；
                // - 扫过该词后、羽化前沿行进在同行其他普通词上时，跳过无关遮罩位置，避免空刷 10.4MB HDR 表面。
                if (masks.isNotEmpty() && flexboxW > 0.5f) {
                    val layout = w.layout
                    if (layout != null &&
                        layout.lineCount > 0 &&
                        hdrRenderer.computePositionInAncestor(w, flexbox, tmpSigFlexPos)
                    ) {
                        val mask = hdrRenderer.findMaskForY(masks, tmpSigFlexPos[1] + w.height * 0.5f)
                        if (mask != null) {
                            val textOriginX = w.compoundPaddingLeft + layout.getLineLeft(0)
                            val textAdvanceW = (layout.getLineRight(0) - layout.getLineLeft(0))
                                .coerceAtLeast(
                                    w.width.toFloat() - w.compoundPaddingLeft - w.compoundPaddingRight,
                                )
                                .coerceAtLeast(1f)
                            val pivotX = w.pivotX
                            val scaleX = w.scaleX.coerceAtLeast(0.01f)
                            val leftInFlex = tmpSigFlexPos[0] + pivotX + (textOriginX - pivotX) * scaleX
                            val spanInFlex = textAdvanceW * scaleX
                            val colors = mask.colors
                            val positions = mask.positions
                            val b0 = AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(
                                leftInFlex, flexboxW, colors, positions,
                            )
                            val b25 = AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(
                                leftInFlex + spanInFlex * 0.25f, flexboxW, colors, positions,
                            )
                            val bMid = AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(
                                leftInFlex + spanInFlex * 0.5f, flexboxW, colors, positions,
                            )
                            val b75 = AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(
                                leftInFlex + spanInFlex * 0.75f, flexboxW, colors, positions,
                            )
                            val b1 = AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(
                                leftInFlex + spanInFlex, flexboxW, colors, positions,
                            )
                            mix((b0 * 255f).toLong())
                            mix((b25 * 255f).toLong())
                            mix((bMid * 255f).toLong())
                            mix((b75 * 255f).toLong())
                            mix((b1 * 255f).toLong())
                            if (isMaskFeatherIntersectingWord(b0, b25, bMid, b75, b1)) {
                                if (colors != null) {
                                    for (ci in colors.indices) mix(colors[ci].toLong())
                                }
                                if (positions != null) {
                                    for (pi in positions.indices) mix((positions[pi] * 1000f).toLong())
                                }
                            }
                        }
                    } else {
                        for (mi in masks.indices) {
                            val m = masks[mi]
                            val colors = m.colors
                            if (colors != null) {
                                for (ci in colors.indices) mix(colors[ci].toLong())
                            }
                            val positions = m.positions
                            if (positions != null) {
                                for (pi in positions.indices) mix((positions[pi] * 1000f).toLong())
                            }
                        }
                    }
                }
            }
        }
        return if (h == 0L) 1L else h
    }

    private fun normalizeForLineMatch(text: String): String {
        val cleaned = AppleLyricsCjkHighlightEngine.cleanHtmlText(text)
        if (cleaned.isEmpty()) return ""
        val out = StringBuilder(cleaned.length)
        for (ch in cleaned) {
            if (!ch.isWhitespace()) out.append(ch)
        }
        return out.toString()
    }

    private fun resolveRowHdrBlurAttenuation(rowView: View): Float {
        val currentRadius = blurHooks().blurState.withExistingRuntimeState(rowView) { state ->
            state.currentBlurRadius
        }
        if (currentRadius != null) {
            return resolveBlurHdrAttenuation(currentRadius)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasRenderEffect(rowView)) {
            return 0f
        }
        return 1f
    }

    /**
     * 判断行视图当前是否**真正处于模糊状态**。
     *
     * 注意不能调用 `blurState.isBlurred(rowView)`：AppleLyricsBlurEngine 会对所有纳入模糊管理的
     * 行调用 `markBlurred`，哪怕活跃行已收敛至 `currentBlurRadius == 0f` 仍留在集合里。
     */
    private fun isRowActivelyBlurred(rowView: View): Boolean {
        val currentRadius = blurHooks().blurState.withExistingRuntimeState(rowView) { state ->
            state.currentBlurRadius
        }
        if (currentRadius != null) {
            return currentRadius > ACTIVE_BLUR_RADIUS_THRESHOLD
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return hasRenderEffect(rowView)
        }
        return false
    }

    private fun hasRenderEffect(view: View): Boolean {
        if (!renderEffectAccessorResolved) {
            renderEffectAccessorResolved = true
            renderEffectGetter = runCatching {
                View::class.java.getMethod("getRenderEffect").apply { isAccessible = true }
            }.getOrNull()
            if (renderEffectGetter == null) {
                renderEffectField = runCatching {
                    View::class.java.getDeclaredField("mRenderEffect").apply { isAccessible = true }
                }.getOrNull()
            }
        }
        renderEffectGetter?.let { getter ->
            return runCatching { getter.invoke(view) != null }.getOrDefault(false)
        }
        renderEffectField?.let { field ->
            return runCatching { field.get(view) != null }.getOrDefault(false)
        }
        return false
    }

    private inline fun logCjkDiagOnce(key: String, message: () -> String) {
        if (!AppleProviderEnvironment.diagnosticsEnabled) return
        if (lastCjkDiagKey == key) return
        lastCjkDiagKey = key
        ProviderLogger.diagnostic(message())
    }

    private fun resolveLyricsRecyclerFromContainer(container: ViewGroup): ViewGroup? {
        val recyclerId = resolveResId(container, "lyrics_main_content", cachedLyricsMainContentId).also {
            cachedLyricsMainContentId = it
        }
        if (recyclerId != 0) {
            val direct = container.findViewById<View>(recyclerId) as? ViewGroup
            if (direct != null && blurHooks().isAppleLyricsRecyclerView(direct)) {
                return direct
            }
        }
        val containerId = resolveResId(container, "recycler_view_gradients", cachedRecyclerGradientsId).also {
            cachedRecyclerGradientsId = it
        }
        if (containerId != 0 && container.id != containerId) {
            return null
        }
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) as? ViewGroup ?: continue
            if (blurHooks().isAppleLyricsRecyclerView(child)) return child
        }
        return null
    }

    private fun findKaraokeLineFlexbox(rowView: View): ViewGroup? {
        flexboxByRowCache[rowView]?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.parent != null) {
                return cached
            }
            flexboxByRowCache.remove(rowView)
        }
        val id = resolveResId(rowView, "karaoke_line_flexbox", cachedKaraokeLineFlexboxId).also {
            cachedKaraokeLineFlexboxId = it
        }
        if (id != 0) {
            val found = rowView.findViewById<View>(id) as? ViewGroup
            if (found != null) {
                flexboxByRowCache[rowView] = WeakReference(found)
                return found
            }
        }
        return null
    }

    private fun computeNestedStructureSig(flexbox: ViewGroup): Int {
        var sig = flexbox.childCount * 31
        for (i in 0 until flexbox.childCount) {
            val child = flexbox.getChildAt(i) ?: continue
            sig = sig * 31 + System.identityHashCode(child)
            if (child is ViewGroup) {
                val gc = child.childCount
                sig = sig * 31 + gc
                if (gc > 0) {
                    val firstSub = child.getChildAt(0)
                    sig = sig * 31 + if (firstSub is ViewGroup) firstSub.childCount else System.identityHashCode(firstSub)
                }
            }
        }
        return sig
    }

    private fun collectForegroundWordViews(flexbox: ViewGroup): List<TextView> {
        val count = flexbox.childCount
        val firstChild = if (count > 0) flexbox.getChildAt(0) else null
        val lastChild = if (count > 0) flexbox.getChildAt(count - 1) else null
        wordViewsByFlexboxCache[flexbox]?.let { cached ->
            val structuralMatch = cached.childCount == count &&
                (count == 0 ||
                    (cached.firstChildRef?.get() === firstChild &&
                        cached.lastChildRef?.get() === lastChild)) &&
                (!cached.hasNestedGroup || cached.nestedStructureSig == computeNestedStructureSig(flexbox))
            if (structuralMatch) {
                var visSig = 0
                val all = cached.allWords
                for (i in all.indices) {
                    if (all[i].visibility == View.VISIBLE) {
                        visSig = visSig * 31 + i + 1
                    }
                }
                if (visSig == cached.visibleSignature) {
                    return cached.visibleWords
                }
                val rebuilt = ArrayList<TextView>(all.size)
                for (i in all.indices) {
                    val tv = all[i]
                    if (tv.visibility == View.VISIBLE) rebuilt.add(tv)
                }
                cached.visibleSignature = visSig
                cached.visibleWords = rebuilt
                return rebuilt
            }
        }
        val wordId = resolveResId(flexbox, "song_lyrics_word", cachedSongLyricsWordId).also {
            cachedSongLyricsWordId = it
        }
        if (wordId == 0) return emptyList()
        val allOut = ArrayList<TextView>(count.coerceAtLeast(4))
        val visOut = ArrayList<TextView>(count.coerceAtLeast(4))
        var hasNestedGroup = false
        var visSig = 0
        fun walk(group: ViewGroup) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i) ?: continue
                if (child is TextView && child.id == wordId) {
                    val idx = allOut.size
                    allOut += child
                    if (child.visibility == View.VISIBLE) {
                        visOut += child
                        visSig = visSig * 31 + idx + 1
                    }
                } else if (child is ViewGroup) {
                    hasNestedGroup = true
                    if (child.visibility == View.VISIBLE) {
                        walk(child)
                    }
                }
            }
        }
        walk(flexbox)
        val nestedSig = if (hasNestedGroup) computeNestedStructureSig(flexbox) else 0
        wordViewsByFlexboxCache[flexbox] = CachedWordViews(
            childCount = count,
            firstChildRef = firstChild?.let(::WeakReference),
            lastChildRef = lastChild?.let(::WeakReference),
            hasNestedGroup = hasNestedGroup,
            nestedStructureSig = nestedSig,
            allWords = allOut,
            visibleSignature = visSig,
            visibleWords = visOut,
        )
        return visOut
    }

    private fun computeRestPositionInAncestor(
        descendant: View,
        ancestor: ViewGroup,
        outPos: FloatArray,
    ): Boolean {
        var x = 0f
        var y = 0f
        var current: View = descendant
        var depth = 0
        while (current !== ancestor && depth < 16) {
            val parent = current.parent as? View ?: return false
            x += current.left - parent.scrollX
            y += current.top - parent.scrollY
            current = parent
            depth++
        }
        if (current !== ancestor) return false
        outPos[0] = x
        outPos[1] = y
        return true
    }

    private fun readAlphaGradientFadeSpec(
        container: ViewGroup,
    ): AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec? {
        val h = container.height.toFloat()
        if (h <= 0f) return null
        if (!fadeMethodsResolved) {
            fadeMethodsResolved = true
            val clazz = container.javaClass
            fadeSizesMethod = runCatching {
                clazz.getMethod("getFadeSizes").apply { isAccessible = true }
            }.getOrNull()
            topFadeColorsMethod = runCatching {
                clazz.getMethod("getTopFadeColors").apply { isAccessible = true }
            }.getOrNull()
            topFadePositionsMethod = runCatching {
                clazz.getMethod("getTopFadePositions").apply { isAccessible = true }
            }.getOrNull()
            bottomFadeColorsMethod = runCatching {
                clazz.getMethod("getBottomFadeColors").apply { isAccessible = true }
            }.getOrNull()
            bottomFadePositionsMethod = runCatching {
                clazz.getMethod("getBottomFadePositions").apply { isAccessible = true }
            }.getOrNull()
        }
        val sizes = fadeSizesMethod?.let { m ->
            runCatching { m.invoke(container) as? Rect }.getOrNull()
        }
        val topColors = topFadeColorsMethod?.let { m ->
            runCatching { m.invoke(container) as? IntArray }.getOrNull()
        }
        val topPositions = topFadePositionsMethod?.let { m ->
            runCatching { m.invoke(container) as? FloatArray }.getOrNull()
        }
        val bottomColors = bottomFadeColorsMethod?.let { m ->
            runCatching { m.invoke(container) as? IntArray }.getOrNull()
        }
        val bottomPositions = bottomFadePositionsMethod?.let { m ->
            runCatching { m.invoke(container) as? FloatArray }.getOrNull()
        }
        return containerFadeSpecScratch.apply {
            containerHeight = h
            paddingTop = container.paddingTop.toFloat()
            paddingBottom = container.paddingBottom.toFloat()
            topFadePx = sizes?.top ?: 0
            bottomFadePx = sizes?.bottom ?: 0
            this.topColors = topColors
            this.topPositions = topPositions
            this.bottomColors = bottomColors
            this.bottomPositions = bottomPositions
        }
    }

    private fun resolveCachedOccluderView(
        parent: ViewGroup,
        resId: Int,
        isTranslations: Boolean,
    ): View? {
        if (resId == 0) return null
        if (occluderParentRef?.get() !== parent) {
            occluderParentRef = WeakReference(parent)
            cachedTranslationsButtonRef = null
            cachedVocalCtrlRef = null
        }
        val cached = (if (isTranslations) cachedTranslationsButtonRef else cachedVocalCtrlRef)?.get()
        if (cached != null && cached.isAttachedToWindow) return cached
        val found = parent.findViewById<View>(resId)
        val ref = found?.let(::WeakReference)
        if (isTranslations) cachedTranslationsButtonRef = ref else cachedVocalCtrlRef = ref
        return found
    }

    /**
     * 收集覆盖在 `recycler_view_gradients` 上方的可见浮动控件（翻译/发音按钮 `translations_button`、
     * 伴唱人声滑块 `vocal_ctrl`）在容器坐标系中的边界矩形，供 HDR 叠层通过 `canvas.clipOutRect` 裁避。
     */
    private fun collectContainerOccluderRects(container: ViewGroup): List<RectF> {
        occluderRectsScratch.clear()
        val parent = container.parent as? ViewGroup ?: return occluderRectsScratch
        container.getLocationOnScreen(tmpContainerLoc)
        val cLeft = tmpContainerLoc[0]
        val cTop = tmpContainerLoc[1]
        val cW = container.width.toFloat()
        val cH = container.height.toFloat()
        if (cW <= 0f || cH <= 0f) return occluderRectsScratch

        val transId = resolveResId(container, "translations_button", cachedTranslationsButtonId).also {
            cachedTranslationsButtonId = it
        }
        val vocalId = resolveResId(container, "vocal_ctrl", cachedVocalCtrlId).also {
            cachedVocalCtrlId = it
        }
        var poolIdx = 0
        fun addIfOccluding(v: View?) {
            if (v == null || poolIdx >= occluderRectPool.size) return
            if (v === container || v.visibility != View.VISIBLE || !v.isShown || v.alpha <= 0.05f) return
            val vw = v.width
            val vh = v.height
            if (vw <= 0 || vh <= 0) return
            v.getLocationOnScreen(tmpOccluderLoc)
            val l = (tmpOccluderLoc[0] - cLeft).toFloat()
            val t = (tmpOccluderLoc[1] - cTop).toFloat()
            val r = l + vw * v.scaleX.coerceAtLeast(0.01f)
            val b = t + vh * v.scaleY.coerceAtLeast(0.01f)
            if (r > 0f && b > 0f && l < cW && t < cH) {
                occluderRectPool[poolIdx++].set(l, t, r, b)
                occluderRectsScratch.add(occluderRectPool[poolIdx - 1])
            }
        }
        addIfOccluding(resolveCachedOccluderView(parent, transId, isTranslations = true))
        addIfOccluding(resolveCachedOccluderView(parent, vocalId, isTranslations = false))
        return occluderRectsScratch
    }

    private fun resetMaskPools() {
        rowMasksPoolCursor = 0
        maskSnapshotPoolCursor = 0
    }

    private fun readFlexboxMasksPooled(
        flexbox: ViewGroup,
    ): List<AppleLyricsHighlightHdrRenderer.FlexboxMaskSnapshot> {
        if (!getAllMasksResolved) {
            getAllMasksResolved = true
            getAllMasksMethod = runCatching {
                flexbox.javaClass.getMethod("getAllMasks").apply { isAccessible = true }
            }.getOrNull()
        }
        val method = getAllMasksMethod ?: return emptyList()
        val rawList = try {
            method.invoke(flexbox) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        if (rawList.isEmpty()) return emptyList()

        val firstMask = rawList.firstOrNull() ?: return emptyList()
        if (!maskFieldsResolved) {
            maskFieldsResolved = true
            resolveMaskFields(firstMask.javaClass)
        }
        val rectField = maskRectField ?: return emptyList()
        val colorsField = maskColorsField ?: return emptyList()
        val positionsField = maskPositionsField

        val outList = if (rowMasksPoolCursor < rowMasksPool.size) {
            rowMasksPool[rowMasksPoolCursor++].also { it.clear() }
        } else {
            ArrayList<AppleLyricsHighlightHdrRenderer.FlexboxMaskSnapshot>(4).also {
                rowMasksPool.add(it)
                rowMasksPoolCursor = rowMasksPool.size
            }
        }
        for (i in rawList.indices) {
            val mask = rawList[i] ?: continue
            val rect = try {
                rectField.get(mask) as? Rect
            } catch (_: Throwable) {
                null
            } ?: continue
            val colors = try {
                colorsField.get(mask) as? IntArray
            } catch (_: Throwable) {
                null
            }
            val positions = positionsField?.let { f ->
                try {
                    f.get(mask) as? FloatArray
                } catch (_: Throwable) {
                    null
                }
            }
            val snapshot = if (maskSnapshotPoolCursor < maskSnapshotPool.size) {
                maskSnapshotPool[maskSnapshotPoolCursor++].also {
                    it.rect = rect
                    it.colors = colors
                    it.positions = positions
                }
            } else {
                AppleLyricsHighlightHdrRenderer.FlexboxMaskSnapshot(
                    rect = rect,
                    colors = colors,
                    positions = positions,
                ).also {
                    maskSnapshotPool.add(it)
                    maskSnapshotPoolCursor = maskSnapshotPool.size
                }
            }
            outList.add(snapshot)
        }
        return outList
    }

    private fun resolveMaskFields(maskClass: Class<*>) {
        val target = gradientMaskTarget
        val profiledRect = target?.runtimeMemberNameOrNull(
            AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_RECT_FIELD,
        )
        val profiledColors = target?.runtimeMemberNameOrNull(
            AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_COLORS_FIELD,
        )
        val profiledPositions = target?.runtimeMemberNameOrNull(
            AppleMusicRuntimeMember.LYRICS_GRADIENT_MASK_POSITIONS_FIELD,
        )

        maskRectField = profiledRect?.let { name ->
            runCatching { maskClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        } ?: maskClass.declaredFields.firstOrNull { it.type == Rect::class.java }
            ?.apply { isAccessible = true }

        maskColorsField = profiledColors?.let { name ->
            runCatching { maskClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        } ?: maskClass.declaredFields.firstOrNull { it.type == IntArray::class.java }
            ?.apply { isAccessible = true }

        maskPositionsField = profiledPositions?.let { name ->
            runCatching { maskClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        } ?: maskClass.declaredFields.firstOrNull { it.type == FloatArray::class.java }
            ?.apply { isAccessible = true }
    }

    private fun resolveResId(view: View, entryName: String, cached: Int): Int {
        if (cached != UNRESOLVED_RES_ID) return cached
        return runCatching {
            view.resources.getIdentifier(entryName, "id", AppleLyricsBlurHooks.APPLE_MUSIC_PACKAGE)
        }.getOrDefault(0)
    }

    internal companion object {
        const val UNRESOLVED_RES_ID = -1
        const val APPLE_LYRICS_SCROLL_STATE_SETTLING = 2
        const val BOTTOM_SHEET_HIDE_THRESHOLD = 0.3f
        const val BOTTOM_SHEET_VISIBLE_THRESHOLD = 0.85f
        const val BOTTOM_SHEET_EXPANDED_THRESHOLD = 0.95f
        const val BOTTOM_SHEET_SETTLED_THRESHOLD = 0.99f
        const val ACTIVE_BLUR_RADIUS_THRESHOLD = 0.5f
        const val BLUR_HDR_FADE_END_RADIUS_PX = 4.0f
        const val POSITION_IDLE_TIMEOUT_MS = 1_500L
        const val VISIBILITY_RECHECK_INTERVAL_MS = 1_000L
        const val OVERLAY_SYNC_INTERVAL_MS = 500L
        const val PIVOT_DELTA_EPSILON = 0.5f
        const val SCALE_DELTA_EPSILON = 0.0005f
        const val TRANSLATION_DELTA_EPSILON = 0.05f
        const val SHADOW_RADIUS_DELTA_EPSILON = 0.05f
        const val SCALE_SNAP_GUARD_EPSILON = 0.015f
        const val TRANSLATION_SNAP_GUARD_EPSILON = 1.5f
        const val GLOW_SNAP_GUARD_ALPHA = 4
        const val SETTLE_COMPLETE_EPSILON = 0.001f
        /** 容忍单人唱段句末气口与下一句起始的轻微重叠（<=150ms 仍按正常连句同步切句）。 */
        const val APPLE_MINOR_OVERLAP_TOLERANCE_MS = 150f
        /** 句尾高光随切句同步收拢的启动延迟与基准时长（0ms 立即温和起收，360ms 内随 kka.g0 同步归零）。 */
        const val APPLE_LINE_SCALE_DOWN_START_DELAY_MS = 0f
        const val APPLE_LINE_SCALE_DOWN_DURATION_MS = 360f
        /** 实测退场后允许继续沿用静态计划的最大剩余时长（略大于 360ms，吸收调度抖动）。 */
        const val OUTGOING_PLAN_SYNC_TOLERANCE_MS = 420.0
        /** 句末缩回终点较 `nextLineBeginMs` 提前量（约 3 帧），对齐整行缩放并吸收时钟微小抖动。 */
        const val APPLE_SWITCH_END_LEAD_MS = 48f
        /** 退场兜底平滑回落基准时长（C2 smootherStep，避免骤降感）。 */
        const val OUTGOING_SCALE_SETTLE_DURATION_MS = 320L
        const val OUTGOING_SCALE_SETTLE_MIN_FRACTION = 0.60f
        /** 退场兜底柔光与 HDR 平滑淡出时长。 */
        const val OUTGOING_GLOW_SETTLE_DURATION_MS = 220L

        internal fun quantizeGlowAlpha(rawAlpha: Int): Int =
            rawAlpha.coerceIn(0, CjkLyricsHighlightPolicy.GLOW_PEAK_ALPHA.toInt())

        internal fun isMaskFeatherIntersectingWord(
            b0: Float,
            b25: Float,
            bMid: Float,
            b75: Float,
            b1: Float,
        ): Boolean {
            val bMin = minOf(b0, b25, bMid, b75, b1)
            val bMax = maxOf(b0, b25, bMid, b75, b1)
            return (bMax - bMin > 0.004f) || (bMid > 0.004f && bMid < 0.996f)
        }

        /**
         * 复现 Apple Music 7.1.0 (1635) `PlayerLyricsViewFragment.f` 的切句提前量与上移动画时长（`480..750ms`）：
         * `gap = clamp(nextLineBeginMs - lineEndMs, 200, 750)`，线性插值到 `[480, 750]`。
         * 当播放进度到达 `nextLineBeginMs - offset` 时启动切句上移，在 `nextLineBeginMs` 正好停稳。
         */
        internal fun resolveAppleLineSwitchOffsetMs(
            lineEndMs: Float,
            nextLineBeginMs: Float?,
        ): Float {
            val rawGap = if (nextLineBeginMs != null && nextLineBeginMs.isFinite()) {
                nextLineBeginMs - lineEndMs
            } else {
                -1f
            }
            val clampedGap = rawGap.coerceIn(200f, 750f)
            val t = (clampedGap - 200f) / 550f
            return 480f + (750f - 480f) * t
        }

        /**
         * 解析 Apple Music 当前行的切句终点 `leaveMs`：
         * - 常规连句及轻微气口重叠（`nextLineBeginMs >= lineEndMs - 150ms`）：直接返回 `nextLineBeginMs`，
         *   使句末高光缩回与 Apple Music 切句上移动画同步完成，不再拖到切句停稳之后；
         * - 明显重叠的双行合唱句（`nextLineBeginMs < lineEndMs - 150ms`）或曲末无下一句：返回 `null`，
         *   保持唱完当前句再自然退场，不提前压扁重叠行。
         */
        internal fun resolveAppleLyricsLeaveMs(
            lineEndMs: Float?,
            nextLineBeginMs: Float?,
        ): Float? {
            if (nextLineBeginMs == null || !nextLineBeginMs.isFinite()) return null
            if (lineEndMs != null && lineEndMs.isFinite() &&
                nextLineBeginMs < lineEndMs - APPLE_MINOR_OVERLAP_TOLERANCE_MS
            ) {
                return null
            }
            return nextLineBeginMs
        }

        /**
         * 计算句尾高光随切句同步起收的时刻 `t_switch`（取消 50ms 死等，与上移动画同帧温和起收）。
         */
        internal fun resolveAppleLineSwitchFadeStartMs(
            lineEndMs: Float?,
            nextLineBeginMs: Float?,
        ): Float? {
            if (lineEndMs == null || !lineEndMs.isFinite()) return null
            val leaveMs = resolveAppleLyricsLeaveMs(lineEndMs, nextLineBeginMs) ?: return null
            val offsetMs = resolveAppleLineSwitchOffsetMs(lineEndMs, leaveMs)
            return leaveMs - offsetMs + APPLE_LINE_SCALE_DOWN_START_DELAY_MS
        }

        /**
         * 计算句尾高光随切句收拢完成时刻 `minOf(t_switch + 360ms, nextLineBegin - 48ms)`：
         * 保证在 Apple Music `kka.g0` 整行缩回完成前顺滑归零，根除中长间隙切句后滞后缩回与起收停滞。
         */
        internal fun resolveAppleLineSwitchFadeEndMs(
            lineEndMs: Float?,
            nextLineBeginMs: Float?,
        ): Float? {
            val startMs = resolveAppleLineSwitchFadeStartMs(lineEndMs, nextLineBeginMs) ?: return null
            val leaveMs = resolveAppleLyricsLeaveMs(lineEndMs, nextLineBeginMs) ?: return null
            return minOf(
                startMs + APPLE_LINE_SCALE_DOWN_DURATION_MS,
                leaveMs - APPLE_SWITCH_END_LEAD_MS,
            )
        }

        internal fun evaluateSwitchSettleFactor(
            elapsedMs: Long,
            startDelayMs: Long = APPLE_LINE_SCALE_DOWN_START_DELAY_MS.toLong(),
            durationMs: Long = APPLE_LINE_SCALE_DOWN_DURATION_MS.toLong(),
        ): Float {
            if (durationMs <= 0L) return 0f
            if (elapsedMs <= startDelayMs) return 1f
            val activeElapsed = elapsedMs - startDelayMs
            if (activeElapsed >= durationMs) return 0f
            val progress = (activeElapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            return (1f - CjkLyricsHighlightPolicy.ease(progress)).coerceIn(0f, 1f)
        }

        internal fun resolveRowActiveForHighlight(
            rowVisible: Boolean,
            isKnownOutgoing: Boolean,
            adapterPos: Int,
            activePositions: Set<Int>,
            blurSuspendedForScroll: Boolean,
            isRowActivelyBlurred: () -> Boolean,
        ): Boolean {
            if (!rowVisible || isKnownOutgoing) return false
            if (activePositions.isNotEmpty() && adapterPos >= 0) {
                return adapterPos in activePositions
            }
            // 手动滚动期间所有行的模糊会被临时挂起清零，不能把「无模糊」误判为活跃行。
            if (blurSuspendedForScroll) return false
            return !isRowActivelyBlurred()
        }

        internal fun resolveBlurHdrAttenuation(blurRadiusPx: Float): Float {
            if (!blurRadiusPx.isFinite() || blurRadiusPx <= ACTIVE_BLUR_RADIUS_THRESHOLD) return 1f
            val span = (BLUR_HDR_FADE_END_RADIUS_PX - ACTIVE_BLUR_RADIUS_THRESHOLD).coerceAtLeast(0.5f)
            val t = ((blurRadiusPx - ACTIVE_BLUR_RADIUS_THRESHOLD) / span).coerceIn(0f, 1f)
            return (1f - CjkLyricsHighlightPolicy.smootherStep(t)).coerceIn(0f, 1f)
        }

        internal fun resolveOutgoingPositions(
            previousActive: Set<Int>,
            currentActive: Set<Int>,
            previousOutgoing: Set<Int>,
        ): Set<Int> {
            val newlyOutgoing = previousActive - currentActive
            if (previousOutgoing.isEmpty() && newlyOutgoing.isEmpty()) return emptySet()
            val merged = LinkedHashSet<Int>(previousOutgoing.size + newlyOutgoing.size)
            for (pos in previousOutgoing) {
                if (pos !in currentActive) merged.add(pos)
            }
            for (pos in newlyOutgoing) {
                if (pos !in currentActive) merged.add(pos)
            }
            return merged
        }

        internal fun resolveOutgoingScaleSettleDurationMs(maxScaleDelta: Float): Long {
            val fullDelta = (CjkLyricsHighlightPolicy.SCALE_MAX - 1f).coerceAtLeast(0.01f)
            val fraction = (maxScaleDelta / fullDelta).coerceIn(OUTGOING_SCALE_SETTLE_MIN_FRACTION, 1f)
            return (OUTGOING_SCALE_SETTLE_DURATION_MS * fraction).roundToLong().coerceAtLeast(1L)
        }

        internal fun evaluateOutgoingSettleFactor(elapsedMs: Long, durationMs: Long): Float {
            if (durationMs <= 0L || elapsedMs >= durationMs) return 0f
            if (elapsedMs <= 0L) return 1f
            val progress = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            return (1f - CjkLyricsHighlightPolicy.smootherStep(progress)).coerceIn(0f, 1f)
        }
    }
}
