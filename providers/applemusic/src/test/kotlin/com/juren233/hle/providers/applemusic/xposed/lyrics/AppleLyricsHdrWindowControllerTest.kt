/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.graphics.Canvas
import android.graphics.Rect
import android.view.Display
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.Executor

class AppleLyricsHdrWindowControllerTest {

    private fun <T> fakeInstance(clazz: Class<T>): T {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null) as Unsafe
        @Suppress("UNCHECKED_CAST")
        return unsafe.allocateInstance(clazz) as T
    }

    /** JVM 单元测试下 `android.graphics.Rect` 为 android.jar stub，使用纯字段替身构造安全矩形。 */
    private fun stubRect(left: Int, top: Int, right: Int, bottom: Int): Rect =
        fakeInstance(Rect::class.java).apply {
            this.left = left
            this.top = top
            this.right = right
            this.bottom = bottom
        }

    @Test
    fun `sdk below 34 stays SDR and never attaches overlay`() {
        val anchor = fakeInstance(View::class.java)
        val display = fakeInstance(Display::class.java)
        var attachCalls = 0

        val controller = AppleLyricsHdrWindowController(
            sdkInt = 33,
            displayProbe = object : AppleLyricsHdrWindowController.DisplayProbe {
                override fun getDisplay(view: View): Display = display
                override fun snapshot(display: Display, sdkInt: Int) =
                    AppleLyricsHdrWindowController.DisplayHdrSnapshot(true, true, 2.0f, 2.5f)
            },
            overlayHost = object : AppleLyricsHdrWindowController.OverlayHost {
                override fun attach(
                    anchorView: View,
                    boundsOnScreen: Rect,
                    desiredHeadroom: Float,
                    sdkInt: Int,
                    drawCallback: (View, Canvas) -> Unit,
                    onAttached: () -> Unit,
                ): Boolean {
                    attachCalls++
                    return true
                }

                override fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int) = Unit
                override fun isOverlayHardwareAccelerated(): Boolean = true
                override fun invalidate() = Unit
                override fun detach() = Unit
            },
        )

        val ratio = controller.update(anchor, stubRect(0, 100, 1200, 2200), shouldRequestHdr = true)
        assertEquals(1f, ratio, 0.0001f)
        assertEquals(0, attachCalls)
        assertFalse(controller.isOverlayAttached)
        assertFalse(controller.isHdrWindowActive)
    }

    @Test
    fun `api 34+ attaches isolated overlay, reacts to headroom and bounds updates, and detaches cleanly`() {
        val anchor = fakeInstance(View::class.java)
        val overlayView = fakeInstance(View::class.java)
        val canvas = fakeInstance(Canvas::class.java)
        val display = fakeInstance(Display::class.java)

        var currentRatio = 1.0f
        var highestRatio = 1.0f
        var registeredCallback: (() -> Unit)? = null
        var unregistered = false
        var headroomNotified = 0
        var overlayAttached = false
        var overlayHw = false
        var attachDesiredHeadroom = 0f
        var updateBoundsCalls = 0
        var invalidateCalls = 0
        var detachCalls = 0
        var capturedDraw: ((View, Canvas) -> Unit)? = null
        var capturedOnAttached: (() -> Unit)? = null
        var drawOverlayRatio = 0f

        val controller = AppleLyricsHdrWindowController(
            sdkInt = 35,
            displayProbe = object : AppleLyricsHdrWindowController.DisplayProbe {
                override fun getDisplay(view: View): Display = display
                override fun snapshot(display: Display, sdkInt: Int) =
                    AppleLyricsHdrWindowController.DisplayHdrSnapshot(
                        isHdr = true,
                        ratioAvailable = true,
                        currentRatio = currentRatio,
                        highestRatio = highestRatio,
                    )

                override fun registerHdrSdrRatioListener(
                    display: Display,
                    sdkInt: Int,
                    executor: Executor,
                    onChanged: () -> Unit,
                ): () -> Unit {
                    registeredCallback = onChanged
                    return { unregistered = true }
                }
            },
            overlayHost = object : AppleLyricsHdrWindowController.OverlayHost {
                override fun attach(
                    anchorView: View,
                    boundsOnScreen: Rect,
                    desiredHeadroom: Float,
                    sdkInt: Int,
                    drawCallback: (View, Canvas) -> Unit,
                    onAttached: () -> Unit,
                ): Boolean {
                    overlayAttached = true
                    attachDesiredHeadroom = desiredHeadroom
                    capturedDraw = drawCallback
                    capturedOnAttached = onAttached
                    return true
                }

                override fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int) {
                    updateBoundsCalls++
                }

                override fun isOverlayHardwareAccelerated(): Boolean = overlayHw
                override fun invalidate() {
                    invalidateCalls++
                }

                override fun detach() {
                    overlayAttached = false
                    detachCalls++
                }
            },
            callbackExecutor = Executor { it.run() },
        )
        controller.onHeadroomChanged = { headroomNotified++ }
        controller.onDrawOverlay = { _, _, ratio -> drawOverlayRatio = ratio }

        val bounds1 = stubRect(0, 200, 1200, 2000)
        // 初次挂接：子窗口尚未完成异步 attach（overlayHw=false）且 headroom 仍为 1.0f。
        val initialRatio = controller.update(anchor, bounds1, shouldRequestHdr = true)
        assertTrue(overlayAttached)
        assertTrue(controller.isOverlayAttached)
        assertEquals(AppleLyricsHdrWindowController.MAX_WORD_HDR_RATIO, attachDesiredHeadroom, 0.001f)
        assertEquals(1f, initialRatio, 0.0001f)
        assertFalse(controller.isHdrWindowActive)

        // 子窗口完成 attach 回调 + Display headroom 异步抬升到 1.84x -> 量化为 1.85x 并允许叠绘。
        overlayHw = true
        capturedOnAttached?.invoke()
        assertEquals(1, headroomNotified)
        currentRatio = 1.84f
        highestRatio = 1.84f
        registeredCallback?.invoke()
        assertEquals(2, headroomNotified)

        val boosted = controller.update(anchor, bounds1, shouldRequestHdr = true)
        assertTrue(controller.isHdrWindowActive)
        assertEquals(1.85f, boosted, 0.001f)

        // 触发 overlay 绘制回调，确认传出精确量化后的 HDR ratio。
        capturedDraw?.invoke(overlayView, canvas)
        assertEquals(1.85f, drawOverlayRatio, 0.001f)

        // 同一矩形不重复调用 updateBounds；矩形变化时才更新布局。
        assertEquals(0, updateBoundsCalls)
        val bounds2 = stubRect(0, 240, 1200, 2040)
        controller.update(anchor, bounds2, shouldRequestHdr = true)
        assertEquals(1, updateBoundsCalls)

        controller.invalidateOverlay()
        assertEquals(1, invalidateCalls)

        // 离开歌词页 / 关开关 -> 立即卸载子窗口并反注册监听。
        controller.update(anchor, bounds2, shouldRequestHdr = false)
        assertFalse(overlayAttached)
        assertFalse(controller.isOverlayAttached)
        assertFalse(controller.isHdrWindowActive)
        assertEquals(1, detachCalls)
        assertTrue(unregistered)
    }

    @Test
    fun `latches attach failure per anchor and resets latch when anchor changes`() {
        val anchor1 = fakeInstance(View::class.java)
        val anchor2 = fakeInstance(View::class.java)
        val display = fakeInstance(Display::class.java)
        var attachAttempts = 0
        var shouldSucceed = false

        val controller = AppleLyricsHdrWindowController(
            sdkInt = 35,
            displayProbe = object : AppleLyricsHdrWindowController.DisplayProbe {
                override fun getDisplay(view: View): Display = display
                override fun snapshot(display: Display, sdkInt: Int) =
                    AppleLyricsHdrWindowController.DisplayHdrSnapshot(true, true, 2.0f, 2.0f)
            },
            overlayHost = object : AppleLyricsHdrWindowController.OverlayHost {
                override fun attach(
                    anchorView: View,
                    boundsOnScreen: Rect,
                    desiredHeadroom: Float,
                    sdkInt: Int,
                    drawCallback: (View, Canvas) -> Unit,
                    onAttached: () -> Unit,
                ): Boolean {
                    attachAttempts++
                    return shouldSucceed
                }

                override fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int) = Unit
                override fun isOverlayHardwareAccelerated(): Boolean = true
                override fun invalidate() = Unit
                override fun detach() = Unit
            },
        )

        val bounds = stubRect(0, 100, 1200, 2000)
        assertEquals(1f, controller.update(anchor1, bounds, shouldRequestHdr = true), 0.0001f)
        assertEquals(1f, controller.update(anchor1, bounds, shouldRequestHdr = true), 0.0001f)
        assertEquals(1, attachAttempts)

        // 切换锚点后重置失败闩锁，允许新页面重新挂接。
        shouldSucceed = true
        val ratio = controller.update(anchor2, bounds, shouldRequestHdr = true)
        assertEquals(2, attachAttempts)
        assertEquals(2.0f, ratio, 0.001f)
        assertTrue(controller.isOverlayAttached)
    }

    @Test
    fun `steady-state update caches display snapshot and refreshes immediately on listener callback`() {
        val anchor = fakeInstance(View::class.java)
        val display = fakeInstance(Display::class.java)
        var snapshotCalls = 0
        var currentRatio = 1.6f
        var highestRatio = 1.6f
        var registeredCallback: (() -> Unit)? = null
        var headroomNotified = 0

        val controller = AppleLyricsHdrWindowController(
            sdkInt = 35,
            displayProbe = object : AppleLyricsHdrWindowController.DisplayProbe {
                override fun getDisplay(view: View): Display = display
                override fun snapshot(display: Display, sdkInt: Int): AppleLyricsHdrWindowController.DisplayHdrSnapshot {
                    snapshotCalls++
                    return AppleLyricsHdrWindowController.DisplayHdrSnapshot(
                        isHdr = true,
                        ratioAvailable = true,
                        currentRatio = currentRatio,
                        highestRatio = highestRatio,
                    )
                }

                override fun registerHdrSdrRatioListener(
                    display: Display,
                    sdkInt: Int,
                    executor: Executor,
                    onChanged: () -> Unit,
                ): () -> Unit {
                    registeredCallback = onChanged
                    return {}
                }
            },
            overlayHost = object : AppleLyricsHdrWindowController.OverlayHost {
                override fun attach(
                    anchorView: View,
                    boundsOnScreen: Rect,
                    desiredHeadroom: Float,
                    sdkInt: Int,
                    drawCallback: (View, Canvas) -> Unit,
                    onAttached: () -> Unit,
                ): Boolean = true

                override fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int) = Unit
                override fun isOverlayHardwareAccelerated(): Boolean = true
                override fun invalidate() = Unit
                override fun detach() = Unit
            },
            callbackExecutor = Executor { it.run() },
        )
        controller.onHeadroomChanged = { headroomNotified++ }

        val bounds = stubRect(0, 100, 1200, 2000)
        // 首次 update 最多查询一次 Display snapshot（不再连续查两次）。
        val r1 = controller.update(anchor, bounds, shouldRequestHdr = true)
        assertEquals(1, snapshotCalls)
        assertEquals(1.6f, r1, 0.001f)
        assertTrue(controller.hasMeasuredHdrHeadroom)

        // 稳态重复 update（监听已注册 + 已测量到 headroom）应命中缓存，0 次 snapshot 查询。
        repeat(5) {
            val r = controller.update(anchor, bounds, shouldRequestHdr = true)
            assertEquals(1.6f, r, 0.001f)
        }
        assertEquals(1, snapshotCalls)

        // Display listener 回调触发后，下次 update 立即重新查询并更新 headroom。
        currentRatio = 2.24f
        highestRatio = 2.24f
        registeredCallback?.invoke()
        assertEquals(1, headroomNotified)

        val r2 = controller.update(anchor, bounds, shouldRequestHdr = true)
        assertEquals(2, snapshotCalls)
        assertEquals(2.25f, r2, 0.001f)

        // 刷新完毕再次进入稳态，继续保持 0 次额外 snapshot 查询。
        assertEquals(2.25f, controller.update(anchor, bounds, shouldRequestHdr = true), 0.001f)
        assertEquals(2, snapshotCalls)
    }

    @Test
    fun `update queries snapshot at most once per call when ratio listener is unavailable`() {
        val anchor = fakeInstance(View::class.java)
        val display = fakeInstance(Display::class.java)
        var snapshotCalls = 0

        val controller = AppleLyricsHdrWindowController(
            sdkInt = 35,
            displayProbe = object : AppleLyricsHdrWindowController.DisplayProbe {
                override fun getDisplay(view: View): Display = display
                override fun snapshot(display: Display, sdkInt: Int): AppleLyricsHdrWindowController.DisplayHdrSnapshot {
                    snapshotCalls++
                    return AppleLyricsHdrWindowController.DisplayHdrSnapshot(true, true, 1.8f, 1.8f)
                }

                override fun registerHdrSdrRatioListener(
                    display: Display,
                    sdkInt: Int,
                    executor: Executor,
                    onChanged: () -> Unit,
                ): (() -> Unit)? = null
            },
            overlayHost = object : AppleLyricsHdrWindowController.OverlayHost {
                override fun attach(
                    anchorView: View,
                    boundsOnScreen: Rect,
                    desiredHeadroom: Float,
                    sdkInt: Int,
                    drawCallback: (View, Canvas) -> Unit,
                    onAttached: () -> Unit,
                ): Boolean = true

                override fun updateBounds(boundsOnScreen: Rect, desiredHeadroom: Float, sdkInt: Int) = Unit
                override fun isOverlayHardwareAccelerated(): Boolean = true
                override fun invalidate() = Unit
                override fun detach() = Unit
            },
        )

        val bounds = stubRect(0, 100, 1200, 2000)
        controller.update(anchor, bounds, shouldRequestHdr = true)
        assertEquals(1, snapshotCalls)
        controller.update(anchor, bounds, shouldRequestHdr = true)
        assertEquals(2, snapshotCalls)
    }
}
