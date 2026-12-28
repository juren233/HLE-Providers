/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.annotation.RequiresApi
import com.juren233.hle.providers.applemusic.xposed.AppleProviderEnvironment
import com.juren233.hle.providers.applemusic.xposed.ProviderLogger
import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import java.util.function.Consumer

/**
 * Apple Music 歌词页局部高光 HDR 的独立透明子窗口控制器（API 34+）。
 *
 * 核心设计（根治全屏 HDR）：
 * - **绝不修改 Apple Music 宿主 `MainActivity.window.colorMode`**。Apple Music 歌词容器
 *   （`AlphaGradientFrameLayout`）、播放页控件、封面页与首页均大量使用 `PorterDuff.Mode.ADD`；
 *   若将宿主 Activity 窗口切换为 `COLOR_MODE_HDR`（FP16 扩展动态范围），所有 `ADD` 叠加层都会
 *   突破 `1.0` 上限变成应用内全屏 HDR。
 * - 改为在宿主 `AlphaGradientFrameLayout` 的精确屏幕矩形上挂接一个独立的透明、不可触摸子窗口
 *   （`TYPE_APPLICATION_PANEL`，绑定宿主 `windowToken`，无需额外悬浮窗权限）：
 *   - 宿主 `MainActivity` 保持 `COLOR_MODE_DEFAULT`（`RGBA_8888` SDR），所有原有画面与控件严格
 *     钳制在 `1.0x` SDR；
 *   - 仅本透明子窗口申请 `COLOR_MODE_HDR`（并在 API 35+ 通过 `desiredHdrHeadroom = 2.5f` 克制
 *     上限），窗口内除正在发光词的 1.5x 超采样 `Gainmap` 字形外全部 `alpha = 0`；
 *   - 切离歌词页、折叠播放页、弹窗/菜单抢焦、暂停或关开关时立刻 `removeViewImmediate` 卸载。
 */
internal class AppleLyricsHdrWindowController(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val displayProbe: DisplayProbe = SystemDisplayProbe,
    private val overlayHost: OverlayHost = SystemOverlayHost,
    private val callbackExecutor: Executor = MainThreadExecutor,
) {
    private var attached: Boolean = false
    private var attachedAnchorRef: WeakReference<View>? = null
    private var failedAnchorRef: WeakReference<View>? = null
    private var ratioListenerDisplayRef: WeakReference<Display>? = null
    private var unregisterRatioListenerHandle: (() -> Unit)? = null
    private var listenerGeneration: Int = 0
    private var snapshotDirty: Boolean = true
    private var cachedDisplayRef: WeakReference<Display>? = null
    private var cachedDisplaySnapshot: DisplayHdrSnapshot? = null
    private var lastBoundsLeft: Int = Int.MIN_VALUE
    private var lastBoundsTop: Int = Int.MIN_VALUE
    private var lastBoundsRight: Int = Int.MIN_VALUE
    private var lastBoundsBottom: Int = Int.MIN_VALUE
    private var hasLastBounds: Boolean = false
    private var lastDiagKey: String = ""

    /** `Display.hdrSdrRatio` 异步变化时在主线程回调，供上层及时重绘透明 HDR 叠层。 */
    internal var onHeadroomChanged: (() -> Unit)? = null

    /** 由上层注册的透明 HDR 叠层绘制回调（在独立 `TYPE_APPLICATION_PANEL` 硬件加速 Canvas 上执行）。 */
    internal var onDrawOverlay: ((overlayView: View, canvas: Canvas, hdrRatio: Float) -> Unit)? = null

    var isOverlayAttached: Boolean = false
        private set

    var hasMeasuredHdrHeadroom: Boolean = false
        private set

    var isHdrWindowActive: Boolean = false
        private set

    var activeTargetRatio: Float = 1f
        private set

    fun update(anchorView: View?, boundsOnScreen: Rect?, shouldRequestHdr: Boolean): Float {
        if (sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            releaseInternal(reason = "sdk_below_34")
            return 1f
        }
        val boundsW = if (boundsOnScreen != null) boundsOnScreen.right - boundsOnScreen.left else 0
        val boundsH = if (boundsOnScreen != null) boundsOnScreen.bottom - boundsOnScreen.top else 0
        if (!shouldRequestHdr || anchorView == null || boundsOnScreen == null ||
            boundsW <= 0 || boundsH <= 0
        ) {
            releaseInternal(reason = if (!shouldRequestHdr) "condition_off" else "invalid_anchor")
            return 1f
        }

        val previousAnchor = attachedAnchorRef?.get()
        if (attached && previousAnchor !== anchorView) {
            releaseInternal(reason = "anchor_changed")
        }
        val failedAnchor = failedAnchorRef?.get()
        if (failedAnchor != null && failedAnchor !== anchorView) {
            failedAnchorRef = null
        }
        if (failedAnchorRef?.get() === anchorView) {
            clearHeadroomState()
            return 1f
        }

        val display = displayProbe.getDisplay(anchorView)
        if (display == null) {
            releaseInternal(reason = "no_display")
            logDiagOnce("no_display") { "Apple lyrics HDR overlay skipped: Display is null" }
            return 1f
        }
        if (cachedDisplayRef?.get() !== display) {
            cachedDisplayRef = WeakReference(display)
            cachedDisplaySnapshot = null
            snapshotDirty = true
        }
        val listenerRegistered = unregisterRatioListenerHandle != null &&
            ratioListenerDisplayRef?.get() === display
        val needSnapshot = !attached ||
            cachedDisplaySnapshot == null ||
            snapshotDirty ||
            !listenerRegistered ||
            !hasMeasuredHdrHeadroom
        val snapshot = if (needSnapshot) {
            displayProbe.snapshot(display, sdkInt).also {
                cachedDisplaySnapshot = it
                snapshotDirty = false
            }
        } else {
            cachedDisplaySnapshot!!
        }
        if (!snapshot.isHdrCapable) {
            releaseInternal(reason = "display_not_hdr")
            logDiagOnce("no_hdr|sdk=$sdkInt|hdr=${snapshot.isHdr}|avail=${snapshot.ratioAvailable}") {
                "Apple lyrics HDR overlay skipped: display not HDR capable (sdk=$sdkInt, isHdr=${snapshot.isHdr}, ratioAvail=${snapshot.ratioAvailable})"
            }
            return 1f
        }

        if (!attached) {
            val ok = try {
                overlayHost.attach(
                    anchorView = anchorView,
                    boundsOnScreen = boundsOnScreen,
                    desiredHeadroom = MAX_WORD_HDR_RATIO,
                    sdkInt = sdkInt,
                    drawCallback = { overlayView, canvas ->
                        val ratio = activeTargetRatio
                        if (attached && isHdrWindowActive && ratio > HEADROOM_EPSILON) {
                            onDrawOverlay?.invoke(overlayView, canvas, ratio)
                        }
                    },
                    onAttached = {
                        if (attached) {
                            snapshotDirty = true
                            onHeadroomChanged?.invoke()
                        }
                    },
                )
            } catch (t: Throwable) {
                logDiagOnce("attach_err|${t.javaClass.simpleName}") {
                    "Apple lyrics HDR overlay attach failed, fallback SDR: ${t.javaClass.simpleName}: ${t.message}"
                }
                false
            }
            if (!ok) {
                failedAnchorRef = WeakReference(anchorView)
                clearHeadroomState()
                return 1f
            }
            attached = true
            isOverlayAttached = true
            attachedAnchorRef = WeakReference(anchorView)
            lastBoundsLeft = boundsOnScreen.left
            lastBoundsTop = boundsOnScreen.top
            lastBoundsRight = boundsOnScreen.right
            lastBoundsBottom = boundsOnScreen.bottom
            hasLastBounds = true
        } else if (!hasLastBounds ||
            lastBoundsLeft != boundsOnScreen.left ||
            lastBoundsTop != boundsOnScreen.top ||
            lastBoundsRight != boundsOnScreen.right ||
            lastBoundsBottom != boundsOnScreen.bottom
        ) {
            runCatching {
                overlayHost.updateBounds(
                    boundsOnScreen = boundsOnScreen,
                    desiredHeadroom = MAX_WORD_HDR_RATIO,
                    sdkInt = sdkInt,
                )
                lastBoundsLeft = boundsOnScreen.left
                lastBoundsTop = boundsOnScreen.top
                lastBoundsRight = boundsOnScreen.right
                lastBoundsBottom = boundsOnScreen.bottom
                hasLastBounds = true
            }
        }

        val isHw = overlayHost.isOverlayHardwareAccelerated()
        if (needSnapshot || isHw != hasMeasuredHdrHeadroom) {
            updateMeasuredHeadroomState(isHw = isHw, snapshot = snapshot)
        }
        ensureRatioListenerRegistered(display)
        logDiagOnce(
            "active|sdk=$sdkInt|attached=$attached|hw=$isHw|headroom=$hasMeasuredHdrHeadroom|" +
                "target=${"%.2f".format(activeTargetRatio)}",
        ) {
            "Apple lyrics HDR overlay active (sdk=$sdkInt, hw=$isHw, headroom=$hasMeasuredHdrHeadroom, " +
                "current=${"%.2f".format(snapshot.currentRatio)}, highest=${"%.2f".format(snapshot.highestRatio)}, " +
                "target=${"%.2f".format(activeTargetRatio)})"
        }
        return activeTargetRatio
    }

    fun invalidateOverlay() {
        if (attached) {
            overlayHost.invalidate()
        }
    }

    fun release() {
        releaseInternal(reason = "explicit_release")
    }

    private fun updateMeasuredHeadroomState(isHw: Boolean, snapshot: DisplayHdrSnapshot) {
        val measured = snapshot.ratioAvailable &&
            snapshot.currentRatio.isFinite() &&
            snapshot.currentRatio > HEADROOM_EPSILON
        hasMeasuredHdrHeadroom = isHw && measured
        if (!hasMeasuredHdrHeadroom) {
            isHdrWindowActive = false
            activeTargetRatio = 1f
            return
        }
        val ratioSource = if (snapshot.highestRatio.isFinite() && snapshot.highestRatio > 1.0f) {
            snapshot.highestRatio
        } else {
            snapshot.currentRatio
        }
        val target = resolveTargetHdrRatioValue(ratioSource)
        isHdrWindowActive = target > HEADROOM_EPSILON
        activeTargetRatio = if (isHdrWindowActive) target else 1f
    }

    private fun clearHeadroomState() {
        hasMeasuredHdrHeadroom = false
        isHdrWindowActive = false
        activeTargetRatio = 1f
    }

    private fun ensureRatioListenerRegistered(display: Display) {
        if (sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (unregisterRatioListenerHandle != null && ratioListenerDisplayRef?.get() === display) {
            return
        }
        unregisterRatioListener()
        val generation = ++listenerGeneration
        val handle = displayProbe.registerHdrSdrRatioListener(display, sdkInt, callbackExecutor) {
            if (listenerGeneration != generation || !attached) return@registerHdrSdrRatioListener
            snapshotDirty = true
            onHeadroomChanged?.invoke()
        }
        if (handle != null) {
            ratioListenerDisplayRef = WeakReference(display)
            unregisterRatioListenerHandle = handle
        }
    }

    private fun unregisterRatioListener() {
        listenerGeneration++
        val handle = unregisterRatioListenerHandle
        unregisterRatioListenerHandle = null
        ratioListenerDisplayRef = null
        if (handle != null) {
            runCatching { handle.invoke() }
        }
    }

    private fun releaseInternal(reason: String) {
        unregisterRatioListener()
        val wasAttached = attached
        attached = false
        isOverlayAttached = false
        attachedAnchorRef = null
        failedAnchorRef = null
        cachedDisplayRef = null
        cachedDisplaySnapshot = null
        snapshotDirty = true
        hasLastBounds = false
        clearHeadroomState()
        if (!wasAttached) return
        runCatching {
            overlayHost.detach()
            logDiagOnce("detached|$reason") {
                "Apple lyrics HDR overlay detached (reason=$reason)"
            }
        }.onFailure { t ->
            logDiagOnce("detach_err|${t.javaClass.simpleName}") {
                "Apple lyrics HDR overlay detach failed: ${t.javaClass.simpleName}: ${t.message}"
            }
        }
    }

    private inline fun logDiagOnce(key: String, message: () -> String) {
        if (!AppleProviderEnvironment.diagnosticsEnabled) return
        if (lastDiagKey == key) return
        lastDiagKey = key
        ProviderLogger.diagnostic(message())
    }

    internal data class DisplayHdrSnapshot(
        val isHdr: Boolean,
        val ratioAvailable: Boolean,
        val currentRatio: Float,
        val highestRatio: Float,
    ) {
        val isHdrCapable: Boolean
            get() = isHdr && (ratioAvailable || (highestRatio.isFinite() && highestRatio > 1.0f))
    }

    internal interface DisplayProbe {
        fun getDisplay(view: View): Display?
        fun snapshot(display: Display, sdkInt: Int): DisplayHdrSnapshot
        fun registerHdrSdrRatioListener(
            display: Display,
            sdkInt: Int,
            executor: Executor,
            onChanged: () -> Unit,
        ): (() -> Unit)? = null
    }

    internal interface OverlayHost {
        fun attach(
            anchorView: View,
            boundsOnScreen: Rect,
            desiredHeadroom: Float,
            sdkInt: Int,
            drawCallback: (View, Canvas) -> Unit,
            onAttached: () -> Unit = {},
        ): Boolean

        fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int)
        fun isOverlayHardwareAccelerated(): Boolean
        fun invalidate()
        fun detach()
    }

    private object SystemDisplayProbe : DisplayProbe {
        override fun getDisplay(view: View): Display? = view.display ?: view.rootView?.display

        override fun snapshot(display: Display, sdkInt: Int): DisplayHdrSnapshot {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                return DisplayHdrSnapshot(false, false, 1f, 1f)
            }
            val isHdr = runCatching { display.isHdr }.getOrDefault(false)
            val ratioAvailable = Api34Display.isHdrSdrRatioAvailable(display)
            val currentRatio = if (ratioAvailable) Api34Display.getHdrSdrRatio(display) else 1f
            val highestRatio = if (Build.VERSION.SDK_INT >= API_LEVEL_BAKLAVA && sdkInt >= API_LEVEL_BAKLAVA) {
                Api36Display.getHighestHdrSdrRatio(display)
            } else {
                1f
            }
            return DisplayHdrSnapshot(
                isHdr = isHdr,
                ratioAvailable = ratioAvailable,
                currentRatio = currentRatio,
                highestRatio = highestRatio,
            )
        }

        override fun registerHdrSdrRatioListener(
            display: Display,
            sdkInt: Int,
            executor: Executor,
            onChanged: () -> Unit,
        ): (() -> Unit)? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                return null
            }
            return Api34Display.registerHdrSdrRatioListener(display, executor, onChanged)
        }
    }

    private object MainThreadExecutor : Executor {
        private val handler by lazy { Handler(Looper.getMainLooper()) }
        override fun execute(command: Runnable) {
            handler.post(command)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34Display {
        fun isHdrSdrRatioAvailable(display: Display): Boolean =
            runCatching { display.isHdrSdrRatioAvailable }.getOrDefault(false)

        fun getHdrSdrRatio(display: Display): Float =
            runCatching {
                display.hdrSdrRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
            }.getOrDefault(1f)

        fun registerHdrSdrRatioListener(
            display: Display,
            executor: Executor,
            onChanged: () -> Unit,
        ): (() -> Unit)? {
            if (!isHdrSdrRatioAvailable(display)) return null
            val listener = Consumer<Display> { onChanged() }
            return runCatching {
                display.registerHdrSdrRatioChangedListener(executor, listener)
                val unregister: () -> Unit = {
                    runCatching { display.unregisterHdrSdrRatioChangedListener(listener) }
                }
                unregister
            }.getOrNull()
        }
    }

    @RequiresApi(API_LEVEL_BAKLAVA)
    private object Api36Display {
        fun getHighestHdrSdrRatio(display: Display): Float =
            runCatching {
                display.highestHdrSdrRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
            }.getOrDefault(1f)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private object Api35LayoutParams {
        fun setDesiredHdrHeadroom(lp: WindowManager.LayoutParams, headroom: Float) {
            runCatching { lp.desiredHdrHeadroom = headroom }
        }
    }

    /** 基于宿主 `Activity` 的 `TYPE_APPLICATION_PANEL` 透明子窗口，宿主自身保持 `COLOR_MODE_DEFAULT`。 */
    private object SystemOverlayHost : OverlayHost {
        private var windowManager: WindowManager? = null
        private var overlayView: OverlaySurfaceView? = null
        private var layoutParams: WindowManager.LayoutParams? = null

        override fun attach(
            anchorView: View,
            boundsOnScreen: Rect,
            desiredHeadroom: Float,
            sdkInt: Int,
            drawCallback: (View, Canvas) -> Unit,
            onAttached: () -> Unit,
        ): Boolean {
            if (!anchorView.isAttachedToWindow) return false
            val token = anchorView.windowToken ?: return false
            val activity = findActivity(anchorView.context)
                ?: findActivity(anchorView.rootView?.context)
                ?: return false
            if (activity.isFinishing || activity.isDestroyed) return false
            val wm = activity.windowManager ?: return false

            detach()

            val view = OverlaySurfaceView(activity, drawCallback, onAttached)
            val lp = WindowManager.LayoutParams(
                boundsOnScreen.width(),
                boundsOnScreen.height(),
                boundsOnScreen.left,
                boundsOnScreen.top,
                WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                this.token = token
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "HLEAppleLyricsHdrOverlay"
                colorMode = ActivityInfo.COLOR_MODE_HDR
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                    sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM
                ) {
                    Api35LayoutParams.setDesiredHdrHeadroom(this, desiredHeadroom)
                }
            }
            wm.addView(view, lp)
            windowManager = wm
            overlayView = view
            layoutParams = lp
            return true
        }

        override fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int) {
            val wm = windowManager ?: return
            val view = overlayView ?: return
            val lp = layoutParams ?: return
            if (!view.isAttachedToWindow) return
            lp.x = boundsOnScreen.left
            lp.y = boundsOnScreen.top
            lp.width = boundsOnScreen.width()
            lp.height = boundsOnScreen.height()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM
            ) {
                Api35LayoutParams.setDesiredHdrHeadroom(lp, desiredHeadroom)
            }
            wm.updateViewLayout(view, lp)
        }

        override fun isOverlayHardwareAccelerated(): Boolean =
            overlayView?.let { it.isAttachedToWindow && it.isHardwareAccelerated } == true

        override fun invalidate() {
            overlayView?.let { if (it.isAttachedToWindow) it.invalidate() }
        }

        override fun detach() {
            val wm = windowManager
            val view = overlayView
            windowManager = null
            overlayView = null
            layoutParams = null
            if (wm != null && view != null) {
                runCatching { wm.removeViewImmediate(view) }
                    .onFailure { runCatching { wm.removeView(view) } }
            }
        }

        private fun findActivity(context: Context?): Activity? {
            var current = context
            var depth = 0
            while (current is ContextWrapper && depth < 16) {
                if (current is Activity) return current
                current = current.baseContext
                depth++
            }
            return current as? Activity
        }
    }

    private class OverlaySurfaceView(
        context: Context,
        private val drawCallback: (View, Canvas) -> Unit,
        private val onAttached: () -> Unit,
    ) : View(context) {
        init {
            setWillNotDraw(false)
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            onAttached()
        }

        override fun onDraw(canvas: Canvas) {
            drawCallback(this, canvas)
        }
    }

    internal companion object {
        const val API_LEVEL_BAKLAVA = 36
        const val HEADROOM_EPSILON = CjkLyricsHighlightPolicy.HDR_HEADROOM_EPSILON
        const val MAX_WORD_HDR_RATIO = CjkLyricsHighlightPolicy.MAX_WORD_HDR_RATIO

        fun resolveTargetHdrRatioValue(rawRatio: Float): Float =
            CjkLyricsHighlightPolicy.resolveTargetHdrRatioValue(rawRatio)
    }
}
