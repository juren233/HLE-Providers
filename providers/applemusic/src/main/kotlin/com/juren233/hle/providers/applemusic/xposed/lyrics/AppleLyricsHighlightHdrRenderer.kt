/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.lyrics

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Gainmap
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.TextPaint
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import com.juren233.hyperlyricsenhanced.common.lyric.CjkLyricsHighlightPolicy
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Apple Music 歌词页局部高光 HDR 叠绘器（API 34+）。
 *
 * 在 `AlphaGradientFrameLayout.dispatchDraw` 退出双层 `saveLayer` 之后，直接向硬件加速窗口
 * `Canvas` 叠绘 1.5x 超采样 `Gainmap` 字形位图：
 * - 同时覆盖 Apple Music 原生英文/拉丁长词发光（`shadowRadius > 0 && alpha(shadowColor) > 0`）
 *   与「补全 CJK 歌词高光」驱动的 CJK 词级高光；
 * - 逐像素对齐原生 `FullWidthAlphaGradientFlexboxLayout` 水平 30dp 扫字遮罩与
 *   `AlphaGradientFrameLayout.getFadeSizes()` 上下边缘渐隐；
 * - 零 `saveLayer`，不压扁 HDR Gainmap；
 * - 绝不调用 `CustomTextView.getText()`（改读 `layout.text`），避免重入字体 Future Hook。
 */
internal class AppleLyricsHighlightHdrRenderer {

    data class FlexboxMaskSnapshot(
        var rect: Rect,
        var colors: IntArray?,
        var positions: FloatArray?,
    )

    private class BoundWordGlyphCache(
        var layoutRef: WeakReference<Layout>,
        var textSizeBits: Int,
        var typefaceRef: WeakReference<Typeface>?,
        var fakeBold: Boolean,
        var skewXBits: Int,
        var letterSpacingBits: Int,
        var fontFeatureSettings: String?,
        var paintFlags: Int,
        var hdrRatioBits: Int,
        var glyph: CachedHdrGlyph,
    )

    private data class GlyphCacheKey(
        val text: String,
        val textSizeBits: Int,
        val typefaceHash: Int,
        val fakeBold: Boolean,
        val skewXBits: Int,
        val letterSpacingBits: Int,
        val fontFeatureSettings: String?,
        val paintFlags: Int,
        val hdrRatioBits: Int,
    )

    private class CachedHdrGlyph(
        val hdrBitmap: Bitmap,
        val offsetLeftFromTextOrigin: Float,
        val offsetTopFromBaseline: Float,
        val logicalWidth: Float,
        val logicalHeight: Float,
    ) {
        /** 绑定含 Gainmap 的双线性 BitmapShader（API 34+ HWUI 自动构建 DeferredGainmapShader，按字形缓存一次）。 */
        val hdrShader: BitmapShader? = createHdrGlyphShader(hdrBitmap)
    }

    private val glyphCache = object : LinkedHashMap<GlyphCacheKey, CachedHdrGlyph>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<GlyphCacheKey, CachedHdrGlyph>?,
        ): Boolean = size > MAX_GLYPH_CACHE_ENTRIES
    }
    private val wordGlyphBindings = WeakIdentityMap<TextView, BoundWordGlyphCache>()

    /** 当前词采样参数（主线程绘制期间复用，消除每词每帧 Kotlin 闭包分配）。 */
    private var curViewLeftInFlex: Float = 0f
    private var curLocalPivotX: Float = 0f
    private var curFlexScaleX: Float = 1f
    private var curFlexboxW: Float = 1f
    private var curMask: FlexboxMaskSnapshot? = null
    private var curIsCjkGlow: Boolean = false
    private var curCjkState: AppleLyricsCjkHighlightEngine.SlotFrameState? = null
    private var curPositionMs: Double = 0.0
    private var curNativeEnv: Float = 0f
    private var curViewAlphaFactor: Float = 1f

    private val rasterPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val hdrBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val hdrShaderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        color = Color.WHITE
    }
    private val hdrMaskColors = IntArray(HDR_GRADIENT_STOPS)
    private val hdrMaskPositions = FloatArray(HDR_GRADIENT_STOPS) { idx ->
        idx.toFloat() / (HDR_GRADIENT_STOPS - 1)
    }
    private val hdrVertFadeColors = IntArray(HDR_VERTICAL_FADE_STOPS)
    private val hdrVertFadePositions = FloatArray(HDR_VERTICAL_FADE_STOPS) { idx ->
        idx.toFloat() / (HDR_VERTICAL_FADE_STOPS - 1)
    }
    private val tmpBounds = Rect()
    private val dstRect = RectF()
    private val viewMatrix = Matrix()
    private val tmpPoint = FloatArray(2)
    private val tmpTopPoint = FloatArray(2)
    private val tmpBottomPoint = FloatArray(2)
    private val tmpFlexPos = FloatArray(2)

    fun clearCache() {
        // 不对已缓存位图同步 recycle()，避免硬件 DisplayList 异步上传期间访问已回收位图。
        glyphCache.clear()
        wordGlyphBindings.clear()
    }

    /**
     * 在 [container]（`AlphaGradientFrameLayout`）的直接窗口 [canvas] 上为单行前景
     * `karaoke_line_flexbox` 内的发光前景词叠绘局部 HDR `Gainmap`。
     */
    fun drawFlexboxHdrOverlays(
        canvas: Canvas,
        container: ViewGroup,
        flexbox: ViewGroup,
        flexboxMasks: List<FlexboxMaskSnapshot>,
        foregroundWordViews: List<TextView>,
        cjkStatesByView: Map<View, AppleLyricsCjkHighlightEngine.SlotFrameState>?,
        positionMs: Double,
        hdrRatio: Float,
        verticalFadeSpec: AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec?,
        occluderRectsInContainer: List<RectF>? = null,
        canvasOffsetX: Float = 0f,
        canvasOffsetY: Float = 0f,
        extraAlphaMultiplier: Float = 1f,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0
        if (hdrRatio <= CjkLyricsHighlightPolicy.HDR_HEADROOM_EPSILON ||
            !canvas.isHardwareAccelerated ||
            extraAlphaMultiplier <= 0.004f
        ) {
            return 0
        }
        val containerW = container.width.toFloat()
        val containerH = container.height.toFloat()
        val flexboxW = flexbox.width.toFloat()
        if (containerW <= 0f || containerH <= 0f || flexboxW <= 0.5f || foregroundWordViews.isEmpty()) {
            return 0
        }

        var drawCalls = 0

        for (i in foregroundWordViews.indices) {
            val wordView = foregroundWordViews[i]
            if (wordView.visibility != View.VISIBLE || wordView.alpha <= 0.01f) continue
            val layout = wordView.layout ?: continue
            if (layout.lineCount <= 0) continue
            val rawText = layout.text ?: continue
            if (rawText.isEmpty()) continue

            val cjkState = cjkStatesByView?.get(wordView)
            val isCjkGlow = cjkState != null && cjkState.emphasizedCjk
            val nativeEnv = if (!isCjkGlow) {
                val shadowRadius = wordView.shadowRadius
                val shadowAlpha = Color.alpha(wordView.shadowColor)
                if (shadowRadius > 0.5f && shadowAlpha > 1) {
                    (shadowAlpha / CjkLyricsHighlightPolicy.GLOW_PEAK_ALPHA).coerceIn(0f, 1f)
                } else {
                    0f
                }
            } else {
                0f
            }
            if (!isCjkGlow && nativeEnv <= 0.004f) continue

            // 计算 wordView -> container 与 wordView -> flexbox 的精确矩阵。
            if (!computeMatrixToAncestor(wordView, container, viewMatrix)) continue
            tmpPoint[0] = wordView.width * 0.5f
            tmpPoint[1] = wordView.height * 0.5f
            viewMatrix.mapPoints(tmpPoint)
            val centerYInContainer = tmpPoint[1]
            if (centerYInContainer < -wordView.height || centerYInContainer > containerH + wordView.height) {
                continue
            }

            val textOriginX = wordView.compoundPaddingLeft + layout.getLineLeft(0)
            val textBaselineY = (wordView.extendedPaddingTop + layout.getLineBaseline(0)).toFloat()
            val textAdvanceW = (layout.getLineRight(0) - layout.getLineLeft(0))
                .coerceAtLeast(wordView.width.toFloat() - wordView.compoundPaddingLeft - wordView.compoundPaddingRight)
                .coerceAtLeast(1f)

            val cached = getOrRasterizeWordHdrGlyph(wordView, layout, rawText, wordView.paint, hdrRatio) ?: continue
            val dstLeft = textOriginX + cached.offsetLeftFromTextOrigin
            val dstTop = textBaselineY + cached.offsetTopFromBaseline
            dstRect.set(
                dstLeft,
                dstTop,
                dstLeft + cached.logicalWidth,
                dstTop + cached.logicalHeight,
            )

            // 将字形顶边与底边映射到 AlphaGradientFrameLayout 坐标系，精确采样原生多段上下渐隐。
            val dstCenterX = dstRect.centerX()
            tmpTopPoint[0] = dstCenterX
            tmpTopPoint[1] = dstRect.top
            tmpBottomPoint[0] = dstCenterX
            tmpBottomPoint[1] = dstRect.bottom
            viewMatrix.mapPoints(tmpTopPoint)
            viewMatrix.mapPoints(tmpBottomPoint)
            val glyphTopYInContainer = tmpTopPoint[1]
            val glyphBottomYInContainer = tmpBottomPoint[1]
            if (maxOf(glyphTopYInContainer, glyphBottomYInContainer) <= 0f ||
                minOf(glyphTopYInContainer, glyphBottomYInContainer) >= containerH
            ) {
                continue
            }

            val v0: Float
            val v25: Float
            val vMid: Float
            val v75: Float
            val v100: Float
            if (verticalFadeSpec != null) {
                v0 = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(glyphTopYInContainer, verticalFadeSpec)
                v25 = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(
                    glyphTopYInContainer + (glyphBottomYInContainer - glyphTopYInContainer) * 0.25f,
                    verticalFadeSpec,
                )
                vMid = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(
                    (glyphTopYInContainer + glyphBottomYInContainer) * 0.5f,
                    verticalFadeSpec,
                )
                v75 = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(
                    glyphTopYInContainer + (glyphBottomYInContainer - glyphTopYInContainer) * 0.75f,
                    verticalFadeSpec,
                )
                v100 = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(glyphBottomYInContainer, verticalFadeSpec)
            } else {
                v0 = 1f
                v25 = 1f
                vMid = 1f
                v75 = 1f
                v100 = 1f
            }
            val vMax = maxOf(v0, v25, vMid, v75, v100)
            val vMin = minOf(v0, v25, vMid, v75, v100)
            if (vMax <= 0.004f) continue
            val useVerticalGradient = verticalFadeSpec != null &&
                (vMax - vMin) > VERTICAL_FADE_GRADIENT_TOLERANCE &&
                cached.hdrShader != null

            // 定位当前 wordView 在 flexbox 坐标系中的位置，用于匹配对应的原生水平扫字遮罩。
            if (!computePositionInAncestor(wordView, flexbox, tmpFlexPos)) continue
            val viewLeftInFlex = tmpFlexPos[0]
            val viewCenterYInFlex = tmpFlexPos[1] + wordView.height * 0.5f
            val mask = findMaskForY(flexboxMasks, viewCenterYInFlex)

            val localLeft = textOriginX
            val localRight = textOriginX + textAdvanceW
            curViewLeftInFlex = viewLeftInFlex
            curLocalPivotX = wordView.pivotX
            curFlexScaleX = wordView.scaleX.coerceAtLeast(0.01f)
            curFlexboxW = flexboxW
            curMask = mask
            curIsCjkGlow = isCjkGlow
            curCjkState = cjkState
            curPositionMs = positionMs
            curNativeEnv = nativeEnv
            val scalarEdgeFade = if (useVerticalGradient) 1f else vMid
            curViewAlphaFactor = wordView.alpha.coerceIn(0f, 1f) * scalarEdgeFade * extraAlphaMultiplier.coerceIn(0f, 1f)

            val a0 = computeCurrentWordAlphaAtLocalX(localLeft)
            val a25 = computeCurrentWordAlphaAtLocalX(localLeft + textAdvanceW * 0.25f)
            val aMid = computeCurrentWordAlphaAtLocalX(localLeft + textAdvanceW * 0.5f)
            val a75 = computeCurrentWordAlphaAtLocalX(localLeft + textAdvanceW * 0.75f)
            val a1 = computeCurrentWordAlphaAtLocalX(localRight)
            val aMin = minOf(a0, a25, aMid, a75, a1)
            val aMax = maxOf(a0, a25, aMid, a75, a1)
            if (aMax <= 1) continue

            canvas.save()
            if (canvasOffsetX != 0f || canvasOffsetY != 0f) {
                canvas.translate(canvasOffsetX, canvasOffsetY)
            }
            canvas.clipRect(0f, 0f, containerW, containerH)
            if (!occluderRectsInContainer.isNullOrEmpty()) {
                for (oi in occluderRectsInContainer.indices) {
                    canvas.clipOutRect(occluderRectsInContainer[oi])
                }
            }
            canvas.concat(viewMatrix)
            val horizontalUniform = (aMax - aMin) <= UNIFORM_ALPHA_TOLERANCE
            if (horizontalUniform && !useVerticalGradient) {
                hdrBitmapPaint.alpha = aMid
                canvas.drawBitmap(cached.hdrBitmap, null, dstRect, hdrBitmapPaint)
                drawCalls++
            } else if (
                drawContinuousGradientHdrBitmap(
                    canvas = canvas,
                    cached = cached,
                    localLeft = localLeft,
                    localRight = localRight,
                    horizontalUniformAlpha = if (horizontalUniform) aMid else -1,
                    verticalFadeSpec = if (useVerticalGradient) verticalFadeSpec else null,
                    glyphTopYInContainer = glyphTopYInContainer,
                    glyphBottomYInContainer = glyphBottomYInContainer,
                )
            ) {
                drawCalls++
            } else {
                if (useVerticalGradient) {
                    curViewAlphaFactor = wordView.alpha.coerceIn(0f, 1f) * vMid * extraAlphaMultiplier.coerceIn(0f, 1f)
                }
                drawCalls += drawSlicedHdrBitmap(
                    canvas = canvas,
                    hdrBmp = cached.hdrBitmap,
                    localLeft = localLeft,
                    localRight = localRight,
                )
            }
            canvas.restore()
        }
        curMask = null
        curCjkState = null
        return drawCalls
    }

    private fun computeCurrentWordAlphaAtLocalX(localX: Float): Int {
        val flexX = curViewLeftInFlex + curLocalPivotX + (localX - curLocalPivotX) * curFlexScaleX
        val mask = curMask
        val maskBrightness = if (mask != null) {
            AppleLyricsCjkHighlightEngine.sampleMaskBrightnessAtX(
                xInFlexbox = flexX,
                flexboxWidth = curFlexboxW,
                colors = mask.colors,
                positions = mask.positions,
            )
        } else {
            1f
        }
        if (maskBrightness <= 0.004f) return 0
        val glowEnv = if (curIsCjkGlow) {
            val state = curCjkState!!
            val runW = (state.runDstRight - state.runDstLeft).coerceAtLeast(0.5f)
            val normInRun = ((flexX - state.runDstLeft) / runW).coerceIn(0f, 1f)
            CjkLyricsHighlightPolicy.highlightSpatialFactor(
                beginMs = state.runBeginMs,
                endMs = state.runEndMs,
                normX = normInRun,
                positionMs = curPositionMs,
                isRtl = state.isRtl,
                fadeStartMs = state.runFadeStartMs,
                fadeEndMs = state.runFadeEndMs,
            )
        } else {
            curNativeEnv
        }
        return (255f * maskBrightness * glowEnv * curViewAlphaFactor)
            .roundToInt()
            .coerceIn(0, 255)
    }

    /**
     * 通过 `ComposeShader(BitmapShader(hdrBitmap), LinearGradient, PorterDuff.Mode.DST_IN)` 在单次 GPU
     * `drawRect` 内逐物理像素连续调制 `DeferredGainmapShader` 扩展范围 HDR 输出（零 `saveLayer`、零竖条阶梯）；
     * 当字形跨过 `AlphaGradientFrameLayout` 上下淡出边界时，同步叠加纵向 `DST_IN` 渐变实现逐像素边缘渐隐。
     */
    private fun drawContinuousGradientHdrBitmap(
        canvas: Canvas,
        cached: CachedHdrGlyph,
        localLeft: Float,
        localRight: Float,
        horizontalUniformAlpha: Int = -1,
        verticalFadeSpec: AppleLyricsCjkHighlightEngine.VerticalEdgeFadeSpec? = null,
        glyphTopYInContainer: Float = 0f,
        glyphBottomYInContainer: Float = 0f,
    ): Boolean {
        val hdrShader = cached.hdrShader ?: return false
        val bw = cached.hdrBitmap.width.toFloat()
        val bh = cached.hdrBitmap.height.toFloat()
        val advanceW = localRight - localLeft
        if (bw <= 0f || bh <= 0f || advanceW <= 0.5f || dstRect.width() <= 0.5f || dstRect.height() <= 0.5f) {
            return false
        }
        val sx = dstRect.width() / bw
        val sy = dstRect.height() / bh

        var composedShader: Shader = hdrShader
        if (horizontalUniformAlpha < 0) {
            var maxStopAlpha = 0
            for (i in 0 until HDR_GRADIENT_STOPS) {
                val x = localLeft + advanceW * hdrMaskPositions[i]
                val a = computeCurrentWordAlphaAtLocalX(x).coerceIn(0, 255)
                if (a > maxStopAlpha) maxStopAlpha = a
                hdrMaskColors[i] = (a shl 24) or 0x00FFFFFF
            }
            if (maxStopAlpha <= 1) return true
            val localGradLeft = (localLeft - dstRect.left) / sx
            val localGradRight = (localRight - dstRect.left) / sx
            if (localGradRight <= localGradLeft + 0.001f) return false
            val maskGradient = LinearGradient(
                localGradLeft,
                0f,
                localGradRight,
                0f,
                hdrMaskColors,
                hdrMaskPositions,
                Shader.TileMode.CLAMP,
            )
            composedShader = ComposeShader(composedShader, maskGradient, PorterDuff.Mode.DST_IN)
        }

        if (verticalFadeSpec != null) {
            val baseAlpha = if (horizontalUniformAlpha >= 0) horizontalUniformAlpha else 255
            var maxVertAlpha = 0
            val ySpan = glyphBottomYInContainer - glyphTopYInContainer
            for (i in 0 until HDR_VERTICAL_FADE_STOPS) {
                val y = glyphTopYInContainer + ySpan * hdrVertFadePositions[i]
                val fade = AppleLyricsCjkHighlightEngine.evaluateVerticalEdgeFadeAtY(y, verticalFadeSpec)
                val a = (baseAlpha * fade).roundToInt().coerceIn(0, 255)
                if (a > maxVertAlpha) maxVertAlpha = a
                hdrVertFadeColors[i] = (a shl 24) or 0x00FFFFFF
            }
            if (maxVertAlpha <= 1) return true
            val vertGradient = LinearGradient(
                0f,
                0f,
                0f,
                bh,
                hdrVertFadeColors,
                hdrVertFadePositions,
                Shader.TileMode.CLAMP,
            )
            composedShader = ComposeShader(composedShader, vertGradient, PorterDuff.Mode.DST_IN)
        }

        hdrShaderPaint.shader = composedShader
        canvas.save()
        canvas.translate(dstRect.left, dstRect.top)
        canvas.scale(sx, sy)
        canvas.drawRect(0f, 0f, bw, bh, hdrShaderPaint)
        hdrShaderPaint.shader = null
        canvas.restore()
        return true
    }

    private fun drawSlicedHdrBitmap(
        canvas: Canvas,
        hdrBmp: Bitmap,
        localLeft: Float,
        localRight: Float,
    ): Int {
        val clipMinX = minOf(dstRect.left, localLeft)
        val clipMaxX = maxOf(dstRect.right, localRight)
        val top = dstRect.top
        val bottom = dstRect.bottom
        return forEachHdrSliceRun(
            clipMinX = clipMinX,
            clipMaxX = clipMaxX,
            localLeft = localLeft,
            localRight = localRight,
            sliceWidthPx = HDR_FEATHER_SLICE_WIDTH_PX,
            maxSlices = MAX_HDR_FEATHER_SLICES,
            alphaAtLocalX = ::computeCurrentWordAlphaAtLocalX,
            onRun = { runLeft, runRight, runAlpha ->
                canvas.save()
                canvas.clipRect(runLeft, top, runRight, bottom)
                hdrBitmapPaint.alpha = runAlpha
                canvas.drawBitmap(hdrBmp, null, dstRect, hdrBitmapPaint)
                canvas.restore()
            },
        )
    }

    private fun getOrRasterizeWordHdrGlyph(
        wordView: TextView,
        layout: Layout,
        rawText: CharSequence,
        sourcePaint: TextPaint,
        hdrRatio: Float,
    ): CachedHdrGlyph? {
        val textSizeBits = sourcePaint.textSize.toRawBits()
        val typeface = sourcePaint.typeface
        val fakeBold = sourcePaint.isFakeBoldText
        val skewXBits = sourcePaint.textSkewX.toRawBits()
        val letterSpacingBits = sourcePaint.letterSpacing.toRawBits()
        val fontFeatureSettings = sourcePaint.fontFeatureSettings
        val paintFlags = sourcePaint.flags
        val hdrRatioBits = hdrRatio.toRawBits()

        val bound = wordGlyphBindings[wordView]
        if (bound != null &&
            bound.layoutRef.get() === layout &&
            bound.textSizeBits == textSizeBits &&
            bound.typefaceRef?.get() === typeface &&
            bound.fakeBold == fakeBold &&
            bound.skewXBits == skewXBits &&
            bound.letterSpacingBits == letterSpacingBits &&
            bound.fontFeatureSettings == fontFeatureSettings &&
            bound.paintFlags == paintFlags &&
            bound.hdrRatioBits == hdrRatioBits
        ) {
            return bound.glyph
        }

        val textStr = rawText.toString()
        if (textStr.isBlank()) return null
        val glyph = getOrRasterizeHdrGlyph(textStr, sourcePaint, hdrRatio) ?: return null
        if (bound != null) {
            bound.layoutRef = WeakReference(layout)
            bound.textSizeBits = textSizeBits
            bound.typefaceRef = typeface?.let(::WeakReference)
            bound.fakeBold = fakeBold
            bound.skewXBits = skewXBits
            bound.letterSpacingBits = letterSpacingBits
            bound.fontFeatureSettings = fontFeatureSettings
            bound.paintFlags = paintFlags
            bound.hdrRatioBits = hdrRatioBits
            bound.glyph = glyph
        } else {
            wordGlyphBindings[wordView] = BoundWordGlyphCache(
                layoutRef = WeakReference(layout),
                textSizeBits = textSizeBits,
                typefaceRef = typeface?.let(::WeakReference),
                fakeBold = fakeBold,
                skewXBits = skewXBits,
                letterSpacingBits = letterSpacingBits,
                fontFeatureSettings = fontFeatureSettings,
                paintFlags = paintFlags,
                hdrRatioBits = hdrRatioBits,
                glyph = glyph,
            )
        }
        return glyph
    }

    private fun getOrRasterizeHdrGlyph(
        slice: String,
        sourcePaint: TextPaint,
        hdrRatio: Float,
    ): CachedHdrGlyph? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        val key = GlyphCacheKey(
            text = slice,
            textSizeBits = sourcePaint.textSize.toRawBits(),
            typefaceHash = System.identityHashCode(sourcePaint.typeface),
            fakeBold = sourcePaint.isFakeBoldText,
            skewXBits = sourcePaint.textSkewX.toRawBits(),
            letterSpacingBits = sourcePaint.letterSpacing.toRawBits(),
            fontFeatureSettings = sourcePaint.fontFeatureSettings,
            paintFlags = sourcePaint.flags,
            hdrRatioBits = hdrRatio.toRawBits(),
        )
        glyphCache[key]?.let { return it }

        var glyphBmp: Bitmap? = null
        var gainmapBitmap: Bitmap? = null
        return try {
            rasterPaint.set(sourcePaint)
            rasterPaint.clearShadowLayer()
            rasterPaint.shader = null
            rasterPaint.color = Color.WHITE
            rasterPaint.isAntiAlias = true
            rasterPaint.isSubpixelText = true
            rasterPaint.isLinearText = true
            rasterPaint.maskFilter = null
            rasterPaint.textSize = sourcePaint.textSize * GLYPH_CACHE_OVERSAMPLE
            rasterPaint.getTextBounds(slice, 0, slice.length, tmpBounds)
            val advancePx = rasterPaint.measureText(slice)
            val leftPx = floor((minOf(0f, tmpBounds.left.toFloat()) - GLYPH_PAD_PX).toDouble()).toFloat()
            val rightPx = ceil((maxOf(advancePx, tmpBounds.right.toFloat()) + GLYPH_PAD_PX).toDouble()).toFloat()
            val topPx = floor((tmpBounds.top.toFloat() - GLYPH_PAD_PX).toDouble()).toFloat()
            val bottomPx = ceil((tmpBounds.bottom.toFloat() + GLYPH_PAD_PX).toDouble()).toFloat()
            val bmpW = (rightPx - leftPx).toInt().coerceAtLeast(1)
            val bmpH = (bottomPx - topPx).toInt().coerceAtLeast(1)
            if (bmpW > MAX_GLYPH_DIM_PX || bmpH > MAX_GLYPH_DIM_PX) return null

            glyphBmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val glyphCanvas = Canvas(glyphBmp)
            glyphCanvas.drawText(slice, -leftPx, -topPx, rasterPaint)

            // 直接在 ARGB_8888 黑色底上用纯白画字生成 Gainmap：与 251002 / Standby 的 ARGB_8888
            // Gainmap 位级一致（避免部分 Vulkan/Skia 驱动下 ALPHA_8 Gainmap 的渲染异常），同时保持
            // 零 getPixels/setPixels 与零 IntArray 分配。
            gainmapBitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val gainCanvas = Canvas(gainmapBitmap)
            gainCanvas.drawColor(Color.BLACK)
            gainCanvas.drawText(slice, -leftPx, -topPx, rasterPaint)
            val gainmap = Gainmap(gainmapBitmap).apply {
                setRatioMin(1f, 1f, 1f)
                setRatioMax(hdrRatio, hdrRatio, hdrRatio)
                setGamma(1f, 1f, 1f)
                setEpsilonSdr(0f, 0f, 0f)
                setEpsilonHdr(0f, 0f, 0f)
                setMinDisplayRatioForHdrTransition(1f)
                setDisplayRatioForFullHdr(hdrRatio)
            }
            glyphBmp.gainmap = gainmap

            val invScale = 1f / GLYPH_CACHE_OVERSAMPLE
            val entry = CachedHdrGlyph(
                hdrBitmap = glyphBmp,
                offsetLeftFromTextOrigin = leftPx * invScale,
                offsetTopFromBaseline = topPx * invScale,
                logicalWidth = bmpW * invScale,
                logicalHeight = bmpH * invScale,
            )
            glyphCache[key] = entry
            entry
        } catch (_: Throwable) {
            glyphBmp?.recycle()
            gainmapBitmap?.recycle()
            null
        }
    }

    internal fun findMaskForY(
        masks: List<FlexboxMaskSnapshot>,
        yInFlexbox: Float,
    ): FlexboxMaskSnapshot? {
        if (masks.isEmpty()) return null
        var best: FlexboxMaskSnapshot? = null
        var bestDist = Float.POSITIVE_INFINITY
        for (i in masks.indices) {
            val mask = masks[i]
            val rect = mask.rect
            if (rect.top <= yInFlexbox && yInFlexbox <= rect.bottom) {
                return mask
            }
            val center = (rect.top + rect.bottom) * 0.5f
            val dist = kotlin.math.abs(yInFlexbox - center)
            if (dist < bestDist) {
                bestDist = dist
                best = mask
            }
        }
        return best
    }

    private fun computeMatrixToAncestor(
        descendant: View,
        ancestor: ViewGroup,
        outMatrix: Matrix,
    ): Boolean {
        outMatrix.reset()
        var current: View = descendant
        var depth = 0
        while (current !== ancestor && depth < 24) {
            val parent = current.parent as? View ?: return false
            if (!current.matrix.isIdentity) {
                outMatrix.postConcat(current.matrix)
            }
            outMatrix.postTranslate(
                (current.left - parent.scrollX).toFloat(),
                (current.top - parent.scrollY).toFloat(),
            )
            current = parent
            depth++
        }
        return current === ancestor
    }

    internal fun computePositionInAncestor(
        descendant: View,
        ancestor: ViewGroup,
        outPos: FloatArray,
    ): Boolean {
        var x = 0f
        var y = 0f
        var current: View = descendant
        var depth = 0
        while (current !== ancestor && depth < 24) {
            val parent = current.parent as? View ?: return false
            x += current.left - parent.scrollX + current.translationX
            y += current.top - parent.scrollY + current.translationY
            current = parent
            depth++
        }
        if (current !== ancestor) return false
        outPos[0] = x
        outPos[1] = y
        return true
    }

    internal companion object {
        const val GLYPH_CACHE_OVERSAMPLE = 1.25f
        const val GLYPH_PAD_PX = 4f
        const val MAX_GLYPH_DIM_PX = 1024
        const val MAX_GLYPH_CACHE_ENTRIES = 160
        const val HDR_GRADIENT_STOPS = 17
        const val HDR_VERTICAL_FADE_STOPS = 9
        const val VERTICAL_FADE_GRADIENT_TOLERANCE = 0.015f
        const val HDR_FEATHER_SLICE_WIDTH_PX = 4f
        const val MAX_HDR_FEATHER_SLICES = 64
        const val UNIFORM_ALPHA_TOLERANCE = 1

        private fun createHdrGlyphShader(hdrBmp: Bitmap): BitmapShader? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
            return try {
                BitmapShader(hdrBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    filterMode = BitmapShader.FILTER_MODE_LINEAR
                }
            } catch (_: Throwable) {
                null
            }
        }

        internal inline fun forEachHdrSliceRun(
            clipMinX: Float,
            clipMaxX: Float,
            localLeft: Float,
            localRight: Float,
            sliceWidthPx: Float = HDR_FEATHER_SLICE_WIDTH_PX,
            maxSlices: Int = MAX_HDR_FEATHER_SLICES,
            alphaAtLocalX: (Float) -> Int,
            onRun: (left: Float, right: Float, alpha: Int) -> Unit,
        ): Int {
            val advanceW = (localRight - localLeft).coerceAtLeast(1f)
            val sliceCount = ceil((advanceW / sliceWidthPx).toDouble())
                .toInt()
                .coerceIn(2, maxSlices)
            val step = advanceW / sliceCount

            var calls = 0
            var runLeft = clipMinX
            var runRight = clipMinX
            var runAlpha = -1
            var prevEdge = clipMinX

            for (s in 0 until sliceCount) {
                val sLeft = if (s == 0) clipMinX else prevEdge
                val sRight = if (s == sliceCount - 1) {
                    clipMaxX
                } else {
                    round((localLeft + (s + 1) * step).toDouble()).toFloat().coerceIn(sLeft, clipMaxX)
                }
                prevEdge = sRight
                if (sRight <= sLeft + 0.01f) continue
                val xMid = localLeft + (s + 0.5f) * step
                val a = alphaAtLocalX(xMid).coerceIn(0, 255)
                if (a == runAlpha) {
                    runRight = sRight
                } else {
                    if (runAlpha > 1 && runRight > runLeft + 0.01f) {
                        onRun(runLeft, runRight, runAlpha)
                        calls++
                    }
                    runLeft = sLeft
                    runRight = sRight
                    runAlpha = a
                }
            }
            if (runAlpha > 1 && runRight > runLeft + 0.01f) {
                onRun(runLeft, runRight, runAlpha)
                calls++
            }
            return calls
        }
    }
}
