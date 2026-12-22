package com.hxy.codeforge.ui.imageeditor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 纯 Kotlin 零第三方依赖 Snapseed 级非破坏性调色与划区引擎。
 *
 * 算法与 Go 内核 `pkg/tools/builtin/image_grade.go` 保持一致：
 * - 全局精调（曝光/亮度/对比度/氛围/高光/阴影/饱和度/自然饱和度/色温/色调）
 * - Snapseed 控制点（U-Point：空间径向衰减 × OKLab 感知色距自动贴边）
 * - 划区蒙版（线性渐变 / 径向椭圆 / 矩形 / 画笔涂抹，支持羽化、反选与局部模糊/马赛克）
 * - 8 色相 HSL 分区调色
 * - Fritsch-Carlson 单调三次样条曲线（RGB / R / G / B）
 * - 突出细节（中频结构 + USM 锐化）、暗角、9 套预设滤镜与几何裁剪/自由旋转
 *
 * 像素核心全部运行在原始 `IntArray`（ARGB_8888）上，纯 JVM 可单测，交互预览控制在 960px 内以保证实时流畅。
 */
data class TuneParams(
    val exposure: Float = 0f,     // -100..100
    val brightness: Float = 0f,   // -100..100
    val contrast: Float = 0f,     // -100..100
    val ambiance: Float = 0f,     // -100..100
    val highlights: Float = 0f,   // -100..100
    val shadows: Float = 0f,      // -100..100
    val saturation: Float = 0f,   // -100..100
    val vibrance: Float = 0f,     // -100..100
    val warmth: Float = 0f,       // -100..100
    val tint: Float = 0f,         // -100..100
) {
    fun isNeutral(): Boolean =
        exposure == 0f && brightness == 0f && contrast == 0f && ambiance == 0f &&
            highlights == 0f && shadows == 0f && saturation == 0f && vibrance == 0f &&
            warmth == 0f && tint == 0f
}

data class SelectivePoint(
    val id: Long,
    val x: Float,                 // 归一化 0..1
    val y: Float,                 // 归一化 0..1
    val radius: Float = 0.28f,    // 归一化 0.05..0.85
    val colorTolerance: Float = 0.35f, // 0.08..1.0（1.0 = 忽略色彩隔离）
    val feather: Float = 0.65f,
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f,
    val structure: Float = 0f,
    val hue: Float = 0f,
) {
    fun isNeutral(): Boolean =
        brightness == 0f && contrast == 0f && saturation == 0f && warmth == 0f && structure == 0f && hue == 0f
}

enum class RegionMaskType(val label: String) {
    LINEAR("线性渐变"),
    RADIAL("径向选区"),
    RECT("矩形划区"),
    BRUSH("画笔涂抹"),
}

data class Point2F(val x: Float, val y: Float)

data class RegionGrade(
    val id: Long,
    val type: RegionMaskType,
    // LINEAR: (x1,y1)->(x2,y2); RADIAL: center=(x1,y1), radii=(rx,ry); RECT: (x1,y1)-(x2,y2)
    val x1: Float = 0.2f,
    val y1: Float = 0.15f,
    val x2: Float = 0.8f,
    val y2: Float = 0.65f,
    val rx: Float = 0.30f,
    val ry: Float = 0.30f,
    val brushStrokes: List<List<Point2F>> = emptyList(),
    val brushSize: Float = 0.06f, // 归一化半径
    val feather: Float = 0.18f,
    val invert: Boolean = false,
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f,
    val structure: Float = 0f,
    val blurRadius: Int = 0,      // 0..18 局部虚化
    val mosaicBlock: Int = 0,     // 0..32 局部马赛克
) {
    fun isNeutral(): Boolean =
        brightness == 0f && contrast == 0f && saturation == 0f && warmth == 0f &&
            structure == 0f && blurRadius <= 0 && mosaicBlock <= 0
}

enum class HslBand(val label: String, val centerDeg: Float, val widthDeg: Float, val swatchArgb: Int) {
    RED("红", 0f, 32f, 0xFFEF4444.toInt()),
    ORANGE("橙", 30f, 30f, 0xFFF97316.toInt()),
    YELLOW("黄", 60f, 32f, 0xFFEAB308.toInt()),
    GREEN("绿", 120f, 48f, 0xFF22C55E.toInt()),
    AQUA("青", 180f, 40f, 0xFF06B6D4.toInt()),
    BLUE("蓝", 235f, 42f, 0xFF3B82F6.toInt()),
    PURPLE("紫", 280f, 35f, 0xFFA855F7.toInt()),
    MAGENTA("品红", 325f, 35f, 0xFFEC4899.toInt()),
}

data class HslBandValue(
    val hue: Float = 0f,        // -100..100 -> ±30°
    val saturation: Float = 0f, // -100..100
    val luminance: Float = 0f,  // -100..100
) {
    fun isNeutral(): Boolean = hue == 0f && saturation == 0f && luminance == 0f
}

enum class CurveChannel(val label: String, val lineArgb: Int) {
    RGB("RGB", 0xFFF5F5F4.toInt()),
    RED("红", 0xFFEF4444.toInt()),
    GREEN("绿", 0xFF22C55E.toInt()),
    BLUE("蓝", 0xFF3B82F6.toInt()),
}

/** 固定 5 控制点曲线（X = 0, 0.25, 0.5, 0.75, 1.0），Y 自由拖拽 0..1。 */
data class CurvesParams(
    val rgb: List<Float> = DEFAULT_Y,
    val r: List<Float> = DEFAULT_Y,
    val g: List<Float> = DEFAULT_Y,
    val b: List<Float> = DEFAULT_Y,
) {
    fun forChannel(ch: CurveChannel): List<Float> = when (ch) {
        CurveChannel.RGB -> rgb
        CurveChannel.RED -> r
        CurveChannel.GREEN -> g
        CurveChannel.BLUE -> b
    }

    fun withChannel(ch: CurveChannel, ys: List<Float>): CurvesParams = when (ch) {
        CurveChannel.RGB -> copy(rgb = ys)
        CurveChannel.RED -> copy(r = ys)
        CurveChannel.GREEN -> copy(g = ys)
        CurveChannel.BLUE -> copy(b = ys)
    }

    fun isNeutral(): Boolean =
        isIdentity(rgb) && isIdentity(r) && isIdentity(g) && isIdentity(b)

    companion object {
        val DEFAULT_X = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        val DEFAULT_Y = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        private fun isIdentity(ys: List<Float>): Boolean =
            ys.size == 5 && ys.indices.all { abs(ys[it] - DEFAULT_Y[it]) < 0.002f }
    }
}

data class DetailsParams(
    val structure: Float = 0f, // -100..100
    val sharpen: Float = 0f,   // 0..100
) {
    fun isNeutral(): Boolean = structure == 0f && sharpen == 0f
}

data class VignetteParams(
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val outerBrightness: Float = 0f, // -100..100
    val innerBrightness: Float = 0f, // -100..100
    val radius: Float = 0.65f,
) {
    fun isNeutral(): Boolean = outerBrightness == 0f && innerBrightness == 0f
}

enum class FilterPreset(val id: String, val label: String) {
    NONE("none", "原图"),
    VIVID("vivid", "鲜明"),
    CINEMA("cinema", "电影"),
    VINTAGE("vintage", "复古"),
    MATTE("matte", "胶片"),
    BW_CONTRAST("bw_contrast", "黑白"),
    PORTRAIT("portrait", "人像"),
    HDR_SCAPE("hdr_scape", "HDR"),
    COOL_NIGHT("cool_night", "冷夜"),
    WARM_SUNSET("warm_sunset", "暖阳"),
}

data class NormalizedRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
) {
    fun isFull(): Boolean = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f
}

data class TransformParams(
    val rotate90: Int = 0,         // 0, 90, 180, 270
    val straightenDeg: Float = 0f, // -45..45
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val cropRect: NormalizedRect = NormalizedRect(),
) {
    fun isNeutral(): Boolean =
        rotate90 % 360 == 0 && abs(straightenDeg) < 0.05f && !flipH && !flipV && cropRect.isFull()
}

data class ImageEditState(
    val tune: TuneParams = TuneParams(),
    val selectivePoints: List<SelectivePoint> = emptyList(),
    val regions: List<RegionGrade> = emptyList(),
    val hsl: Map<HslBand, HslBandValue> = emptyMap(),
    val curves: CurvesParams = CurvesParams(),
    val details: DetailsParams = DetailsParams(),
    val vignette: VignetteParams = VignetteParams(),
    val filterPreset: FilterPreset = FilterPreset.NONE,
    val filterStrength: Float = 1f,
    val transform: TransformParams = TransformParams(),
) {
    fun isNeutral(): Boolean =
        tune.isNeutral() &&
            selectivePoints.all { it.isNeutral() } &&
            regions.all { it.isNeutral() } &&
            hsl.values.all { it.isNeutral() } &&
            curves.isNeutral() &&
            details.isNeutral() &&
            vignette.isNeutral() &&
            filterPreset == FilterPreset.NONE &&
            transform.isNeutral()
}

data class PixelBuffer(
    val width: Int,
    val height: Int,
    val pixels: IntArray, // ARGB_8888
)

/**
 * 纯 JVM 像素渲染管线（无 Android 依赖，可直接跑在 JVM 单测与后台协程中）。
 */
object ImageGradeCore {

    fun render(
        source: PixelBuffer,
        state: ImageEditState,
        applyCropAndRotate: Boolean = true,
    ): PixelBuffer {
        var cur = if (applyCropAndRotate && !state.transform.isNeutral()) {
            applyTransform(source, state.transform)
        } else {
            PixelBuffer(source.width, source.height, source.pixels.copyOf())
        }

        if (!state.tune.isNeutral()) {
            applyTuneInPlace(cur, state.tune)
        }
        if (state.selectivePoints.any { !it.isNeutral() }) {
            applySelectivePointsInPlace(cur, state.selectivePoints)
        }
        if (state.regions.any { !it.isNeutral() }) {
            applyRegionsInPlace(cur, state.regions)
        }
        if (state.hsl.values.any { !it.isNeutral() }) {
            applyHslInPlace(cur, state.hsl)
        }
        if (!state.curves.isNeutral()) {
            applyCurvesInPlace(cur, state.curves)
        }
        if (!state.details.isNeutral()) {
            applyDetailsInPlace(cur, state.details)
        }
        if (!state.vignette.isNeutral()) {
            applyVignetteInPlace(cur, state.vignette)
        }
        if (state.filterPreset != FilterPreset.NONE && state.filterStrength > 0.001f) {
            applyPresetFilterInPlace(cur, state.filterPreset, state.filterStrength)
        }
        return cur
    }

    /**
     * 生成 Snapseed 风格红色蒙版叠加层，用于直观查看控制点或划区实际影响范围。
     */
    fun renderMaskPreview(
        base: PixelBuffer,
        point: SelectivePoint? = null,
        region: RegionGrade? = null,
    ): PixelBuffer {
        val w = base.width
        val h = base.height
        val out = base.pixels.copyOf()
        val minDim = min(w, h).toFloat().coerceAtLeast(1f)

        if (point != null) {
            val cx = point.x * w
            val cy = point.y * h
            val rad = (point.radius * minDim).coerceAtLeast(4f)
            val innerR = rad * (1f - point.feather.coerceIn(0.05f, 1f))
            val refLab = sampleRefOKLab(base, cx, cy)
            val tol = point.colorTolerance.coerceIn(0.05f, 1f)
            val useColor = tol < 0.99f
            val sigma = tol * 0.48f
            val inv2Sig = 1f / (2f * sigma * sigma)

            val minY = floor(cy - rad).toInt().coerceIn(0, h - 1)
            val maxY = ceil(cy + rad).toInt().coerceIn(0, h - 1)
            val minX = floor(cx - rad).toInt().coerceIn(0, w - 1)
            val maxX = ceil(cx + rad).toInt().coerceIn(0, w - 1)
            val lab = FloatArray(3)
            for (y in minY..maxY) {
                val dy = y - cy
                val dy2 = dy * dy
                val row = y * w
                for (x in minX..maxX) {
                    val dx = x - cx
                    val dist = sqrt(dx * dx + dy2)
                    if (dist >= rad) continue
                    var wgt = 1f - smoothstep(innerR, rad, dist)
                    val px = out[row + x]
                    if (useColor) {
                        rgbToOKLab(
                            ((px ushr 16) and 0xFF) / 255f,
                            ((px ushr 8) and 0xFF) / 255f,
                            (px and 0xFF) / 255f,
                            lab,
                        )
                        val dL = (lab[0] - refLab[0]) * 0.85f
                        val dA = (lab[1] - refLab[1]) * 1.4f
                        val dB = (lab[2] - refLab[2]) * 1.4f
                        wgt *= exp(-(dL * dL + dA * dA + dB * dB) * inv2Sig)
                    }
                    if (wgt > 0.02f) {
                        out[row + x] = tintRubyMask(px, wgt * 0.62f)
                    }
                }
            }
        } else if (region != null) {
            val mask = computeRegionMask(w, h, region)
            for (i in out.indices) {
                val wgt = mask[i]
                if (wgt > 0.02f) {
                    out[i] = tintRubyMask(out[i], wgt * 0.62f)
                }
            }
        }
        return PixelBuffer(w, h, out)
    }

    private fun tintRubyMask(argb: Int, alpha: Float): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val nr = (r * (1f - alpha) + 235f * alpha).roundToInt().coerceIn(0, 255)
        val ng = (g * (1f - alpha) + 52f * alpha).roundToInt().coerceIn(0, 255)
        val nb = (b * (1f - alpha) + 52f * alpha).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    private fun applyTransform(src: PixelBuffer, t: TransformParams): PixelBuffer {
        var cur = src
        // 1. 翻转
        if (t.flipH || t.flipV) {
            val w = cur.width
            val h = cur.height
            val dst = IntArray(w * h)
            for (y in 0 until h) {
                val dy = if (t.flipV) h - 1 - y else y
                val sRow = y * w
                val dRow = dy * w
                for (x in 0 until w) {
                    val dx = if (t.flipH) w - 1 - x else x
                    dst[dRow + dx] = cur.pixels[sRow + x]
                }
            }
            cur = PixelBuffer(w, h, dst)
        }
        // 2. 90° 倍数旋转
        val rot = ((t.rotate90 % 360) + 360) % 360
        if (rot != 0) {
            val w = cur.width
            val h = cur.height
            cur = when (rot) {
                90 -> {
                    val dst = IntArray(w * h)
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            dst[x * h + (h - 1 - y)] = cur.pixels[y * w + x]
                        }
                    }
                    PixelBuffer(h, w, dst)
                }
                180 -> {
                    val dst = IntArray(w * h)
                    for (i in 0 until w * h) {
                        dst[w * h - 1 - i] = cur.pixels[i]
                    }
                    PixelBuffer(w, h, dst)
                }
                270 -> {
                    val dst = IntArray(w * h)
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            dst[(w - 1 - x) * h + y] = cur.pixels[y * w + x]
                        }
                    }
                    PixelBuffer(h, w, dst)
                }
                else -> cur
            }
        }
        // 3. 自由角度微调（自动内接裁剪去黑边）
        if (abs(t.straightenDeg) >= 0.05f) {
            cur = rotateArbitraryAutoCrop(cur, t.straightenDeg)
        }
        // 4. 比例/矩形裁剪
        if (!t.cropRect.isFull()) {
            val w = cur.width
            val h = cur.height
            val x0 = (t.cropRect.left.coerceIn(0f, 1f) * w).roundToInt().coerceIn(0, w - 1)
            val y0 = (t.cropRect.top.coerceIn(0f, 1f) * h).roundToInt().coerceIn(0, h - 1)
            val x1 = (t.cropRect.right.coerceIn(0f, 1f) * w).roundToInt().coerceIn(x0 + 1, w)
            val y1 = (t.cropRect.bottom.coerceIn(0f, 1f) * h).roundToInt().coerceIn(y0 + 1, h)
            val nw = (x1 - x0).coerceAtLeast(1)
            val nh = (y1 - y0).coerceAtLeast(1)
            val dst = IntArray(nw * nh)
            for (y in 0 until nh) {
                System.arraycopy(cur.pixels, (y0 + y) * w + x0, dst, y * nw, nw)
            }
            cur = PixelBuffer(nw, nh, dst)
        }
        return cur
    }

    private fun rotateArbitraryAutoCrop(src: PixelBuffer, deg: Float): PixelBuffer {
        val w = src.width
        val h = src.height
        val rad = deg * PI / 180.0
        val cosA = cos(rad)
        val sinA = sin(rad)
        val absRad = abs(rad) % (PI / 2.0)
        val s = sin(absRad)
        val c = cos(absRad)
        val sideLong = max(w, h).toDouble()
        val sideShort = min(w, h).toDouble()
        val wide = w >= h
        val (cw, ch) = if (sideShort <= 2.0 * s * c * sideLong || abs(s - c) < 1e-6) {
            val x = 0.5 * sideShort
            if (wide) (x / s) to (x / c) else (x / c) to (x / s)
        } else {
            val cos2a = c * c - s * s
            ((w * c - h * s) / cos2a) to ((h * c - w * s) / cos2a)
        }
        val outW = floor(cw).toInt().coerceIn(1, w)
        val outH = floor(ch).toInt().coerceIn(1, h)
        val dst = IntArray(outW * outH)
        val scx = w * 0.5
        val scy = h * 0.5
        val dcx = outW * 0.5
        val dcy = outH * 0.5

        for (y in 0 until outH) {
            val dy = y + 0.5 - dcy
            val row = y * outW
            for (x in 0 until outW) {
                val dx = x + 0.5 - dcx
                val sx = (dx * cosA + dy * sinA + scx - 0.5).toFloat()
                val sy = (-dx * sinA + dy * cosA + scy - 0.5).toFloat()
                dst[row + x] = sampleBilinear(src, sx, sy)
            }
        }
        return PixelBuffer(outW, outH, dst)
    }

    private fun sampleBilinear(src: PixelBuffer, sx: Float, sy: Float): Int {
        val w = src.width
        val h = src.height
        val x0 = floor(sx).toInt().coerceIn(0, w - 1)
        val y0 = floor(sy).toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceIn(0, w - 1)
        val y1 = (y0 + 1).coerceIn(0, h - 1)
        val wx = (sx - x0).coerceIn(0f, 1f)
        val wy = (sy - y0).coerceIn(0f, 1f)
        val w00 = (1f - wx) * (1f - wy)
        val w10 = wx * (1f - wy)
        val w01 = (1f - wx) * wy
        val w11 = wx * wy

        val c00 = src.pixels[y0 * w + x0]
        val c10 = src.pixels[y0 * w + x1]
        val c01 = src.pixels[y1 * w + x0]
        val c11 = src.pixels[y1 * w + x1]

        val a = (w00 * ((c00 ushr 24) and 0xFF) + w10 * ((c10 ushr 24) and 0xFF) +
            w01 * ((c01 ushr 24) and 0xFF) + w11 * ((c11 ushr 24) and 0xFF)).roundToInt().coerceIn(0, 255)
        val r = (w00 * ((c00 ushr 16) and 0xFF) + w10 * ((c10 ushr 16) and 0xFF) +
            w01 * ((c01 ushr 16) and 0xFF) + w11 * ((c11 ushr 16) and 0xFF)).roundToInt().coerceIn(0, 255)
        val g = (w00 * ((c00 ushr 8) and 0xFF) + w10 * ((c10 ushr 8) and 0xFF) +
            w01 * ((c01 ushr 8) and 0xFF) + w11 * ((c11 ushr 8) and 0xFF)).roundToInt().coerceIn(0, 255)
        val b = (w00 * (c00 and 0xFF) + w10 * (c10 and 0xFF) +
            w01 * (c01 and 0xFF) + w11 * (c11 and 0xFF)).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun gradePixel(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        exposure: Float,
        brightness: Float,
        contrast: Float,
        ambiance: Float,
        highlights: Float,
        shadows: Float,
        saturation: Float,
        vibrance: Float,
        warmth: Float,
        tint: Float,
        hueDeg: Float,
        outRgb: FloatArray,
    ) {
        var r = rIn
        var g = gIn
        var b = bIn

        if (exposure != 0f) {
            val gain = 2.0.pow((exposure / 50.0)).toFloat()
            r *= gain
            g *= gain
            b *= gain
        }
        if (brightness != 0f) {
            val shift = brightness / 100f * 0.45f
            r += shift
            g += shift
            b += shift
        }
        if (warmth != 0f) {
            val w = warmth / 100f * 0.18f
            r += w
            g += w * 0.15f
            b -= w
        }
        if (tint != 0f) {
            val t = tint / 100f * 0.16f
            r += t * 0.5f
            g -= t
            b += t * 0.5f
        }
        if (highlights != 0f || shadows != 0f || ambiance != 0f) {
            val r0 = r.coerceIn(0f, 1f)
            val g0 = g.coerceIn(0f, 1f)
            val b0 = b.coerceIn(0f, 1f)
            val luma = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
            var delta = 0f
            if (shadows != 0f) {
                val sw = (1f - luma) * (1f - luma)
                delta += (shadows / 100f) * 0.48f * sw
            }
            if (highlights != 0f) {
                val hw = luma * luma
                delta += (highlights / 100f) * 0.48f * hw
            }
            if (ambiance != 0f) {
                val amb = ambiance / 100f
                val mid = 4f * luma * (1f - luma)
                val sw = (1f - luma) * (1f - luma)
                val hw = luma * luma
                delta += amb * (0.24f * sw - 0.14f * hw + 0.08f * mid)
            }
            r += delta
            g += delta
            b += delta
            if (ambiance != 0f) {
                val ambSat = 1f + (ambiance / 100f) * 0.22f
                val l2 = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = l2 + (r - l2) * ambSat
                g = l2 + (g - l2) * ambSat
                b = l2 + (b - l2) * ambSat
            }
        }
        if (contrast != 0f) {
            val cf0 = (100f + contrast) / 100f
            val cf = cf0 * cf0
            r = (r - 0.5f) * cf + 0.5f
            g = (g - 0.5f) * cf + 0.5f
            b = (b - 0.5f) * cf + 0.5f
        }
        if (hueDeg != 0f) {
            val hsl = FloatArray(3)
            rgbToHsl(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f), hsl)
            var h = (hsl[0] + hueDeg / 360f) % 1f
            if (h < 0f) h += 1f
            hslToRgb(h, hsl[1], hsl[2], outRgb)
            r = outRgb[0]
            g = outRgb[1]
            b = outRgb[2]
        }
        if (saturation != 0f || vibrance != 0f) {
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            var satF = 1f + saturation / 100f
            if (vibrance != 0f) {
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val curSat = mx - mn
                val skinProtect = if (r > g && g > b && r - b > 0.08f) 0.65f else 1f
                satF += (vibrance / 100f) * (1f - curSat) * skinProtect
            }
            if (satF < 0f) satF = 0f
            r = luma + (r - luma) * satF
            g = luma + (g - luma) * satF
            b = luma + (b - luma) * satF
        }
        outRgb[0] = r.coerceIn(0f, 1f)
        outRgb[1] = g.coerceIn(0f, 1f)
        outRgb[2] = b.coerceIn(0f, 1f)
    }

    private fun applyTuneInPlace(buf: PixelBuffer, t: TuneParams) {
        val px = buf.pixels
        val rgb = FloatArray(3)
        for (i in px.indices) {
            val c = px[i]
            val a = (c ushr 24) and 0xFF
            gradePixel(
                ((c ushr 16) and 0xFF) / 255f,
                ((c ushr 8) and 0xFF) / 255f,
                (c and 0xFF) / 255f,
                t.exposure, t.brightness, t.contrast, t.ambiance, t.highlights,
                t.shadows, t.saturation, t.vibrance, t.warmth, t.tint, 0f,
                rgb,
            )
            px[i] = (a shl 24) or
                ((rgb[0] * 255f).roundToInt() shl 16) or
                ((rgb[1] * 255f).roundToInt() shl 8) or
                (rgb[2] * 255f).roundToInt()
        }
    }

    private fun sampleRefOKLab(buf: PixelBuffer, cx: Float, cy: Float): FloatArray {
        val w = buf.width
        val h = buf.height
        val sx0 = (cx.roundToInt() - 1).coerceIn(0, w - 1)
        val sx1 = (cx.roundToInt() + 1).coerceIn(0, w - 1)
        val sy0 = (cy.roundToInt() - 1).coerceIn(0, h - 1)
        val sy1 = (cy.roundToInt() + 1).coerceIn(0, h - 1)
        var sr = 0f
        var sg = 0f
        var sb = 0f
        var cnt = 0
        for (sy in sy0..sy1) {
            val row = sy * w
            for (sx in sx0..sx1) {
                val c = buf.pixels[row + sx]
                sr += ((c ushr 16) and 0xFF) / 255f
                sg += ((c ushr 8) and 0xFF) / 255f
                sb += (c and 0xFF) / 255f
                cnt++
            }
        }
        val out = FloatArray(3)
        rgbToOKLab(sr / cnt, sg / cnt, sb / cnt, out)
        return out
    }

    private fun applySelectivePointsInPlace(buf: PixelBuffer, points: List<SelectivePoint>) {
        val w = buf.width
        val h = buf.height
        val minDim = min(w, h).toFloat().coerceAtLeast(1f)
        val rgb = FloatArray(3)
        val lab = FloatArray(3)

        for (pt in points) {
            if (pt.isNeutral()) continue
            val cx = pt.x * w
            val cy = pt.y * h
            val rad = (pt.radius * minDim).coerceAtLeast(4f)
            val innerR = rad * (1f - pt.feather.coerceIn(0.05f, 1f))
            val refLab = sampleRefOKLab(buf, cx, cy)
            val tol = pt.colorTolerance.coerceIn(0.05f, 1f)
            val useColor = tol < 0.99f
            val sigma = tol * 0.48f
            val inv2Sig = 1f / (2f * sigma * sigma)

            val blurRef = if (pt.structure != 0f) {
                val br = (minDim * 0.008f).roundToInt().coerceIn(2, 10)
                boxBlur(buf, br, 1)
            } else null
            val structK = pt.structure.coerceIn(-100f, 100f) / 100f * 0.9f

            val minY = floor(cy - rad).toInt().coerceIn(0, h - 1)
            val maxY = ceil(cy + rad).toInt().coerceIn(0, h - 1)
            val minX = floor(cx - rad).toInt().coerceIn(0, w - 1)
            val maxX = ceil(cx + rad).toInt().coerceIn(0, w - 1)

            val srcCopy = buf.pixels.copyOf()
            for (y in minY..maxY) {
                val dy = y - cy
                val dy2 = dy * dy
                val row = y * w
                for (x in minX..maxX) {
                    val dx = x - cx
                    val dist = sqrt(dx * dx + dy2)
                    if (dist >= rad) continue
                    var wgt = 1f - smoothstep(innerR, rad, dist)
                    if (wgt <= 0.001f) continue
                    val idx = row + x
                    val c = srcCopy[idx]
                    val a = (c ushr 24) and 0xFF
                    val sr = ((c ushr 16) and 0xFF) / 255f
                    val sg = ((c ushr 8) and 0xFF) / 255f
                    val sb = (c and 0xFF) / 255f

                    if (useColor) {
                        rgbToOKLab(sr, sg, sb, lab)
                        val dL = (lab[0] - refLab[0]) * 0.85f
                        val dA = (lab[1] - refLab[1]) * 1.4f
                        val dB = (lab[2] - refLab[2]) * 1.4f
                        wgt *= exp(-(dL * dL + dA * dA + dB * dB) * inv2Sig)
                        if (wgt <= 0.001f) continue
                    }

                    gradePixel(
                        sr, sg, sb,
                        0f, pt.brightness, pt.contrast, 0f, 0f, 0f,
                        pt.saturation, 0f, pt.warmth, 0f, pt.hue,
                        rgb,
                    )
                    var tr = rgb[0]
                    var tg = rgb[1]
                    var tb = rgb[2]
                    if (blurRef != null) {
                        val bc = blurRef.pixels[idx]
                        tr = (tr + (tr - ((bc ushr 16) and 0xFF) / 255f) * structK).coerceIn(0f, 1f)
                        tg = (tg + (tg - ((bc ushr 8) and 0xFF) / 255f) * structK).coerceIn(0f, 1f)
                        tb = (tb + (tb - (bc and 0xFF) / 255f) * structK).coerceIn(0f, 1f)
                    }
                    val nr = ((sr * (1f - wgt) + tr * wgt) * 255f).roundToInt().coerceIn(0, 255)
                    val ng = ((sg * (1f - wgt) + tg * wgt) * 255f).roundToInt().coerceIn(0, 255)
                    val nb = ((sb * (1f - wgt) + tb * wgt) * 255f).roundToInt().coerceIn(0, 255)
                    buf.pixels[idx] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }
    }

    private fun computeRegionMask(w: Int, h: Int, reg: RegionGrade): FloatArray {
        val mask = FloatArray(w * h)
        val minDim = min(w, h).toFloat().coerceAtLeast(1f)
        val featherPx = (reg.feather.coerceIn(0.01f, 0.8f) * minDim).coerceAtLeast(1f)

        when (reg.type) {
            RegionMaskType.LINEAR -> {
                val lx1 = reg.x1 * w
                val ly1 = reg.y1 * h
                val lx2 = reg.x2 * w
                val ly2 = reg.y2 * h
                val dx = lx2 - lx1
                val dy = ly2 - ly1
                val l2 = (dx * dx + dy * dy).coerceAtLeast(1f)
                for (y in 0 until h) {
                    val row = y * w
                    val oy = y - ly1
                    for (x in 0 until w) {
                        val t = ((x - lx1) * dx + oy * dy) / l2
                        val v = 1f - smoothstep(0f, 1f, t)
                        mask[row + x] = if (reg.invert) 1f - v else v
                    }
                }
            }
            RegionMaskType.RADIAL -> {
                val cx = reg.x1 * w
                val cy = reg.y1 * h
                val rx = (reg.rx * w).coerceAtLeast(4f)
                val ry = (reg.ry * h).coerceAtLeast(4f)
                val inner = (1f - reg.feather.coerceIn(0.05f, 0.95f)).coerceAtLeast(0.02f)
                for (y in 0 until h) {
                    val row = y * w
                    val ny = (y - cy) / ry
                    val ny2 = ny * ny
                    for (x in 0 until w) {
                        val nx = (x - cx) / rx
                        val d = sqrt(nx * nx + ny2)
                        val v = 1f - smoothstep(inner, 1f, d)
                        mask[row + x] = if (reg.invert) 1f - v else v
                    }
                }
            }
            RegionMaskType.RECT -> {
                val x0 = min(reg.x1, reg.x2) * w
                val x1 = max(reg.x1, reg.x2) * w
                val y0 = min(reg.y1, reg.y2) * h
                val y1 = max(reg.y1, reg.y2) * h
                for (y in 0 until h) {
                    val row = y * w
                    val dyOut = max(max(y0 - y, 0f), y - y1)
                    for (x in 0 until w) {
                        val dxOut = max(max(x0 - x, 0f), x - x1)
                        val outDist = hypot(dxOut.toDouble(), dyOut.toDouble()).toFloat()
                        val v = if (outDist > 0f) {
                            1f - smoothstep(0f, featherPx, outDist)
                        } else {
                            val inDist = min(min(x - x0, x1 - x), min(y - y0, y1 - y))
                            smoothstep(0f, featherPx * 0.5f, inDist) * 0.5f + 0.5f
                        }
                        mask[row + x] = if (reg.invert) 1f - v else v
                    }
                }
            }
            RegionMaskType.BRUSH -> {
                val brushR = (reg.brushSize * minDim).coerceAtLeast(4f)
                val innerR = (brushR * 0.55f).coerceAtLeast(1f)
                val outerR = brushR * 1.25f
                for (stroke in reg.brushStrokes) {
                    if (stroke.isEmpty()) continue
                    for (sIdx in stroke.indices) {
                        val p1x = stroke[sIdx].x * w
                        val p1y = stroke[sIdx].y * h
                        val p2x = if (sIdx + 1 < stroke.size) stroke[sIdx + 1].x * w else p1x
                        val p2y = if (sIdx + 1 < stroke.size) stroke[sIdx + 1].y * h else p1y
                        val minX = floor(min(p1x, p2x) - outerR).toInt().coerceIn(0, w - 1)
                        val maxX = ceil(max(p1x, p2x) + outerR).toInt().coerceIn(0, w - 1)
                        val minY = floor(min(p1y, p2y) - outerR).toInt().coerceIn(0, h - 1)
                        val maxY = ceil(max(p1y, p2y) + outerR).toInt().coerceIn(0, h - 1)
                        val dx = p2x - p1x
                        val dy = p2y - p1y
                        val l2 = dx * dx + dy * dy
                        for (y in minY..maxY) {
                            val row = y * w
                            for (x in minX..maxX) {
                                val dist = if (l2 < 1e-4f) {
                                    hypot((x - p1x).toDouble(), (y - p1y).toDouble()).toFloat()
                                } else {
                                    val t = (((x - p1x) * dx + (y - p1y) * dy) / l2).coerceIn(0f, 1f)
                                    hypot((x - (p1x + t * dx)).toDouble(), (y - (p1y + t * dy)).toDouble()).toFloat()
                                }
                                if (dist < outerR) {
                                    val v = 1f - smoothstep(innerR, outerR, dist)
                                    val idx = row + x
                                    if (v > mask[idx]) mask[idx] = v
                                }
                            }
                        }
                    }
                }
                if (reg.invert) {
                    for (i in mask.indices) mask[i] = 1f - mask[i]
                }
            }
        }
        return mask
    }

    private fun applyRegionsInPlace(buf: PixelBuffer, regions: List<RegionGrade>) {
        val w = buf.width
        val h = buf.height
        val minDim = min(w, h).toFloat().coerceAtLeast(1f)
        val rgb = FloatArray(3)

        for (reg in regions) {
            if (reg.isNeutral()) continue
            val mask = computeRegionMask(w, h, reg)
            val blurBuf = if (reg.blurRadius > 0) boxBlur(buf, reg.blurRadius.coerceIn(1, 20), 2) else null
            val mosaicBuf = if (reg.mosaicBlock >= 2) makeMosaic(buf, reg.mosaicBlock.coerceIn(2, 48)) else null
            val structRef = if (reg.structure != 0f) {
                boxBlur(buf, (minDim * 0.008f).roundToInt().coerceIn(2, 10), 1)
            } else null
            val structK = reg.structure.coerceIn(-100f, 100f) / 100f * 0.9f
            val hasTone = reg.brightness != 0f || reg.contrast != 0f || reg.saturation != 0f || reg.warmth != 0f

            for (i in buf.pixels.indices) {
                val wgt = mask[i]
                if (wgt <= 0.001f) continue
                val orig = buf.pixels[i]
                val a = (orig ushr 24) and 0xFF
                val sr = ((orig ushr 16) and 0xFF) / 255f
                val sg = ((orig ushr 8) and 0xFF) / 255f
                val sb = (orig and 0xFF) / 255f

                val basePx = mosaicBuf?.pixels?.get(i) ?: blurBuf?.pixels?.get(i) ?: orig
                var tr = ((basePx ushr 16) and 0xFF) / 255f
                var tg = ((basePx ushr 8) and 0xFF) / 255f
                var tb = (basePx and 0xFF) / 255f

                if (hasTone) {
                    gradePixel(
                        tr, tg, tb,
                        0f, reg.brightness, reg.contrast, 0f, 0f, 0f,
                        reg.saturation, 0f, reg.warmth, 0f, 0f,
                        rgb,
                    )
                    tr = rgb[0]
                    tg = rgb[1]
                    tb = rgb[2]
                }
                if (structRef != null) {
                    val bc = structRef.pixels[i]
                    tr = (tr + (tr - ((bc ushr 16) and 0xFF) / 255f) * structK).coerceIn(0f, 1f)
                    tg = (tg + (tg - ((bc ushr 8) and 0xFF) / 255f) * structK).coerceIn(0f, 1f)
                    tb = (tb + (tb - (bc and 0xFF) / 255f) * structK).coerceIn(0f, 1f)
                }
                val nr = ((sr * (1f - wgt) + tr * wgt) * 255f).roundToInt().coerceIn(0, 255)
                val ng = ((sg * (1f - wgt) + tg * wgt) * 255f).roundToInt().coerceIn(0, 255)
                val nb = ((sb * (1f - wgt) + tb * wgt) * 255f).roundToInt().coerceIn(0, 255)
                buf.pixels[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    private fun applyHslInPlace(buf: PixelBuffer, hslMap: Map<HslBand, HslBandValue>) {
        val active = hslMap.entries.filter { !it.value.isNeutral() }
        if (active.isEmpty()) return
        val px = buf.pixels
        val hsl = FloatArray(3)
        val rgb = FloatArray(3)
        for (i in px.indices) {
            val c = px[i]
            val a = (c ushr 24) and 0xFF
            rgbToHsl(
                ((c ushr 16) and 0xFF) / 255f,
                ((c ushr 8) and 0xFF) / 255f,
                (c and 0xFF) / 255f,
                hsl,
            )
            val sat = hsl[1]
            if (sat < 0.015f) continue
            val deg = hsl[0] * 360f
            val satGate = smoothstep(0.02f, 0.14f, sat)
            var totalH = 0f
            var totalS = 0f
            var totalL = 0f
            for ((band, adj) in active) {
                var diff = abs(deg - band.centerDeg)
                if (diff > 180f) diff = 360f - diff
                if (diff >= band.widthDeg) continue
                val wgt = 0.5f * (1f + cos(PI.toFloat() * diff / band.widthDeg)) * satGate
                totalH += (adj.hue / 100f) * (30f / 360f) * wgt
                totalS += (adj.saturation / 100f) * wgt
                totalL += (adj.luminance / 100f) * 0.45f * wgt
            }
            if (totalH == 0f && totalS == 0f && totalL == 0f) continue
            var nh = (hsl[0] + totalH) % 1f
            if (nh < 0f) nh += 1f
            val ns = (sat * (1f + totalS)).coerceIn(0f, 1f)
            val nl = (hsl[2] + totalL * hsl[2] * (1f - hsl[2]) * 3.2f + totalL * 0.25f).coerceIn(0f, 1f)
            hslToRgb(nh, ns, nl, rgb)
            px[i] = (a shl 24) or
                ((rgb[0] * 255f).roundToInt() shl 16) or
                ((rgb[1] * 255f).roundToInt() shl 8) or
                (rgb[2] * 255f).roundToInt()
        }
    }

    private fun applyCurvesInPlace(buf: PixelBuffer, curves: CurvesParams) {
        val lutRGB = buildMonotoneCurveLut(CurvesParams.DEFAULT_X, curves.rgb)
        val lutR = buildMonotoneCurveLut(CurvesParams.DEFAULT_X, curves.r)
        val lutG = buildMonotoneCurveLut(CurvesParams.DEFAULT_X, curves.g)
        val lutB = buildMonotoneCurveLut(CurvesParams.DEFAULT_X, curves.b)
        val px = buf.pixels
        for (i in px.indices) {
            val c = px[i]
            val a = (c ushr 24) and 0xFF
            val r = lutR[lutRGB[(c ushr 16) and 0xFF]]
            val g = lutG[lutRGB[(c ushr 8) and 0xFF]]
            val b = lutB[lutRGB[c and 0xFF]]
            px[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** Fritsch-Carlson 单调三次样条 256 项 LUT，保证无过冲平滑影调。 */
    internal fun buildMonotoneCurveLut(xsNorm: List<Float>, ysNorm: List<Float>): IntArray {
        val lut = IntArray(256) { it }
        if (xsNorm.size < 2 || xsNorm.size != ysNorm.size) return lut
        val n = xsNorm.size
        val xs = FloatArray(n) { xsNorm[it].coerceIn(0f, 1f) * 255f }
        val ys = FloatArray(n) { ysNorm[it].coerceIn(0f, 1f) * 255f }
        val dx = FloatArray(n - 1) { (xs[it + 1] - xs[it]).coerceAtLeast(1e-3f) }
        val sec = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / dx[it] }
        val m = FloatArray(n)
        m[0] = sec[0]
        m[n - 1] = sec[n - 2]
        for (i in 1 until n - 1) {
            m[i] = if (sec[i - 1] * sec[i] <= 0f) 0f else (sec[i - 1] + sec[i]) * 0.5f
        }
        for (i in 0 until n - 1) {
            if (abs(sec[i]) < 1e-6f) {
                m[i] = 0f
                m[i + 1] = 0f
            } else {
                val a = m[i] / sec[i]
                val b = m[i + 1] / sec[i]
                if (a * a + b * b > 9f) {
                    val tau = 3f / sqrt(a * a + b * b)
                    m[i] = tau * a * sec[i]
                    m[i + 1] = tau * b * sec[i]
                }
            }
        }
        var seg = 0
        for (x in 0..255) {
            val fx = x.toFloat()
            while (seg < n - 2 && fx > xs[seg + 1]) seg++
            val h = dx[seg]
            val t = ((fx - xs[seg]) / h).coerceIn(0f, 1f)
            val t2 = t * t
            val t3 = t2 * t
            val v = (2 * t3 - 3 * t2 + 1) * ys[seg] +
                (t3 - 2 * t2 + t) * h * m[seg] +
                (-2 * t3 + 3 * t2) * ys[seg + 1] +
                (t3 - t2) * h * m[seg + 1]
            lut[x] = v.roundToInt().coerceIn(0, 255)
        }
        return lut
    }

    private fun applyDetailsInPlace(buf: PixelBuffer, d: DetailsParams) {
        val minDim = min(buf.width, buf.height).toFloat().coerceAtLeast(1f)
        if (d.structure != 0f) {
            val rad = (minDim * 0.008f).roundToInt().coerceIn(2, 10)
            val blurred = boxBlur(buf, rad, 1)
            val amt = d.structure.coerceIn(-100f, 100f) / 100f * 0.95f
            val px = buf.pixels
            for (i in px.indices) {
                val c = px[i]
                val bc = blurred.pixels[i]
                val a = (c ushr 24) and 0xFF
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                val k = amt * (0.35f + 0.65f * 4f * luma * (1f - luma))
                val nr = (r + (r - ((bc ushr 16) and 0xFF)) * k).roundToInt().coerceIn(0, 255)
                val ng = (g + (g - ((bc ushr 8) and 0xFF)) * k).roundToInt().coerceIn(0, 255)
                val nb = (b + (b - (bc and 0xFF)) * k).roundToInt().coerceIn(0, 255)
                px[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        if (d.sharpen > 0f) {
            val blurred = boxBlur(buf, 1, 1)
            val amt = d.sharpen.coerceIn(0f, 100f) / 100f * 1.6f
            val px = buf.pixels
            for (i in px.indices) {
                val c = px[i]
                val bc = blurred.pixels[i]
                val a = (c ushr 24) and 0xFF
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val dr = r - ((bc ushr 16) and 0xFF)
                val dg = g - ((bc ushr 8) and 0xFF)
                val db = b - (bc and 0xFF)
                val nr = if (abs(dr) >= 4) (r + dr * amt).roundToInt().coerceIn(0, 255) else r
                val ng = if (abs(dg) >= 4) (g + dg * amt).roundToInt().coerceIn(0, 255) else g
                val nb = if (abs(db) >= 4) (b + db * amt).roundToInt().coerceIn(0, 255) else b
                px[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    private fun applyVignetteInPlace(buf: PixelBuffer, v: VignetteParams) {
        val w = buf.width
        val h = buf.height
        val cx = v.cx * w
        val cy = v.cy * h
        val halfDiag = hypot(w * 0.5, h * 0.5).toFloat().coerceAtLeast(1f)
        val rad = v.radius.coerceIn(0.2f, 1.4f) * halfDiag
        val innerR = rad * 0.45f
        val outerB = v.outerBrightness.coerceIn(-100f, 100f) / 100f
        val innerB = v.innerBrightness.coerceIn(-100f, 100f) / 100f
        val px = buf.pixels
        for (y in 0 until h) {
            val dy = y - cy
            val dy2 = dy * dy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val d = sqrt(dx * dx + dy2)
                val t = smoothstep(innerR, rad * 1.35f, d)
                val factor = (1f + innerB * 0.35f * (1f - t) + outerB * 0.85f * t).coerceAtLeast(0.05f)
                val idx = row + x
                val c = px[idx]
                val a = (c ushr 24) and 0xFF
                val r = (((c ushr 16) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
                val g = (((c ushr 8) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
                val b = ((c and 0xFF) * factor).roundToInt().coerceIn(0, 255)
                px[idx] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun applyPresetFilterInPlace(buf: PixelBuffer, preset: FilterPreset, strength: Float) {
        val orig = if (strength < 0.999f) buf.pixels.copyOf() else null
        when (preset) {
            FilterPreset.NONE -> return
            FilterPreset.VIVID -> applyTuneInPlace(buf, TuneParams(contrast = 16f, ambiance = 22f, vibrance = 32f, saturation = 12f))
            FilterPreset.CINEMA -> {
                applyTuneInPlace(buf, TuneParams(contrast = 18f, shadows = 12f, highlights = -15f, warmth = 10f, saturation = -6f))
                applyCurvesInPlace(
                    buf,
                    CurvesParams(
                        r = listOf(0.02f, 0.23f, 0.51f, 0.80f, 0.98f),
                        g = listOf(0.03f, 0.25f, 0.50f, 0.75f, 0.97f),
                        b = listOf(0.09f, 0.28f, 0.50f, 0.72f, 0.91f),
                    ),
                )
            }
            FilterPreset.VINTAGE -> {
                applyTuneInPlace(buf, TuneParams(contrast = -10f, warmth = 24f, saturation = -22f, shadows = 18f))
                applyCurvesInPlace(buf, CurvesParams(rgb = listOf(0.08f, 0.27f, 0.52f, 0.78f, 0.95f)))
                applyVignetteInPlace(buf, VignetteParams(outerBrightness = -35f))
            }
            FilterPreset.MATTE -> {
                applyCurvesInPlace(buf, CurvesParams(rgb = listOf(0.10f, 0.25f, 0.51f, 0.77f, 0.94f)))
                applyTuneInPlace(buf, TuneParams(saturation = -14f, ambiance = 10f))
            }
            FilterPreset.BW_CONTRAST -> {
                val px = buf.pixels
                for (i in px.indices) {
                    val c = px[i]
                    val a = (c ushr 24) and 0xFF
                    val y = (0.2126f * ((c ushr 16) and 0xFF) + 0.7152f * ((c ushr 8) and 0xFF) + 0.0722f * (c and 0xFF))
                        .roundToInt().coerceIn(0, 255)
                    px[i] = (a shl 24) or (y shl 16) or (y shl 8) or y
                }
                applyDetailsInPlace(buf, DetailsParams(structure = 25f, sharpen = 18f))
                applyCurvesInPlace(buf, CurvesParams(rgb = listOf(0f, 0.16f, 0.50f, 0.85f, 1f)))
            }
            FilterPreset.PORTRAIT -> {
                applyTuneInPlace(buf, TuneParams(exposure = 6f, shadows = 18f, highlights = -12f, warmth = 8f, vibrance = 12f))
                applyDetailsInPlace(buf, DetailsParams(structure = -12f, sharpen = 10f))
            }
            FilterPreset.HDR_SCAPE -> {
                applyTuneInPlace(buf, TuneParams(ambiance = 45f, shadows = 35f, highlights = -30f, vibrance = 25f))
                applyDetailsInPlace(buf, DetailsParams(structure = 45f, sharpen = 22f))
            }
            FilterPreset.COOL_NIGHT -> {
                applyTuneInPlace(buf, TuneParams(contrast = 16f, warmth = -26f, tint = 8f, shadows = -8f, highlights = 12f, saturation = -8f))
            }
            FilterPreset.WARM_SUNSET -> {
                applyTuneInPlace(buf, TuneParams(warmth = 32f, tint = 10f, ambiance = 24f, highlights = -10f, vibrance = 22f))
            }
        }
        if (orig != null) {
            val s = strength.coerceIn(0f, 1f)
            val inv = 1f - s
            val px = buf.pixels
            for (i in px.indices) {
                val o = orig[i]
                val n = px[i]
                val a = (n ushr 24) and 0xFF
                val r = (((o ushr 16) and 0xFF) * inv + ((n ushr 16) and 0xFF) * s).roundToInt()
                val g = (((o ushr 8) and 0xFF) * inv + ((n ushr 8) and 0xFF) * s).roundToInt()
                val b = ((o and 0xFF) * inv + (n and 0xFF) * s).roundToInt()
                px[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun boxBlur(src: PixelBuffer, radius: Int, passes: Int): PixelBuffer {
        val w = src.width
        val h = src.height
        val r = radius.coerceIn(1, 25)
        var cur = src.pixels.copyOf()
        var tmp = IntArray(w * h)
        val div = 2 * r + 1
        repeat(passes) {
            // 水平滑动窗口 O(W*H)
            for (y in 0 until h) {
                val row = y * w
                var sr = 0
                var sg = 0
                var sb = 0
                var sa = 0
                for (k in -r..r) {
                    val c = cur[row + k.coerceIn(0, w - 1)]
                    sa += (c ushr 24) and 0xFF
                    sr += (c ushr 16) and 0xFF
                    sg += (c ushr 8) and 0xFF
                    sb += c and 0xFF
                }
                for (x in 0 until w) {
                    tmp[row + x] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                    val rem = cur[row + (x - r).coerceIn(0, w - 1)]
                    val add = cur[row + (x + r + 1).coerceIn(0, w - 1)]
                    sa += ((add ushr 24) and 0xFF) - ((rem ushr 24) and 0xFF)
                    sr += ((add ushr 16) and 0xFF) - ((rem ushr 16) and 0xFF)
                    sg += ((add ushr 8) and 0xFF) - ((rem ushr 8) and 0xFF)
                    sb += (add and 0xFF) - (rem and 0xFF)
                }
            }
            // 垂直滑动窗口 O(W*H)
            for (x in 0 until w) {
                var sr = 0
                var sg = 0
                var sb = 0
                var sa = 0
                for (k in -r..r) {
                    val c = tmp[k.coerceIn(0, h - 1) * w + x]
                    sa += (c ushr 24) and 0xFF
                    sr += (c ushr 16) and 0xFF
                    sg += (c ushr 8) and 0xFF
                    sb += c and 0xFF
                }
                for (y in 0 until h) {
                    cur[y * w + x] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                    val rem = tmp[(y - r).coerceIn(0, h - 1) * w + x]
                    val add = tmp[(y + r + 1).coerceIn(0, h - 1) * w + x]
                    sa += ((add ushr 24) and 0xFF) - ((rem ushr 24) and 0xFF)
                    sr += ((add ushr 16) and 0xFF) - ((rem ushr 16) and 0xFF)
                    sg += ((add ushr 8) and 0xFF) - ((rem ushr 8) and 0xFF)
                    sb += (add and 0xFF) - (rem and 0xFF)
                }
            }
        }
        return PixelBuffer(w, h, cur)
    }

    private fun makeMosaic(src: PixelBuffer, block: Int): PixelBuffer {
        val w = src.width
        val h = src.height
        val dst = src.pixels.copyOf()
        var by = 0
        while (by < h) {
            val ey = min(by + block, h)
            var bx = 0
            while (bx < w) {
                val ex = min(bx + block, w)
                var sr = 0L
                var sg = 0L
                var sb = 0L
                var sa = 0L
                var cnt = 0L
                for (y in by until ey) {
                    val row = y * w
                    for (x in bx until ex) {
                        val c = src.pixels[row + x]
                        sa += (c ushr 24) and 0xFF
                        sr += (c ushr 16) and 0xFF
                        sg += (c ushr 8) and 0xFF
                        sb += c and 0xFF
                        cnt++
                    }
                }
                val avg = (((sa / cnt).toInt()) shl 24) or
                    (((sr / cnt).toInt()) shl 16) or
                    (((sg / cnt).toInt()) shl 8) or
                    (sb / cnt).toInt()
                for (y in by until ey) {
                    val row = y * w
                    for (x in bx until ex) {
                        dst[row + x] = avg
                    }
                }
                bx += block
            }
            by += block
        }
        return PixelBuffer(w, h, dst)
    }

    private fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()

    internal fun rgbToOKLab(r: Float, g: Float, b: Float, out: FloatArray) {
        val lr = srgbToLinear(r)
        val lg = srgbToLinear(g)
        val lb = srgbToLinear(b)
        val l = cbrt((0.4122214708 * lr + 0.5363325363 * lg + 0.0514459929 * lb)).toFloat()
        val m = cbrt((0.2119034982 * lr + 0.6806995451 * lg + 0.1073969566 * lb)).toFloat()
        val s = cbrt((0.0883024619 * lr + 0.2817188376 * lg + 0.6299787005 * lb)).toFloat()
        out[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        out[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
        out[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
    }

    private fun rgbToHsl(r: Float, g: Float, b: Float, out: FloatArray) {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) * 0.5f
        val d = mx - mn
        if (d < 1e-6f) {
            out[0] = 0f
            out[1] = 0f
            out[2] = l
            return
        }
        val s = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
        var h = when (mx) {
            r -> (g - b) / d + (if (g < b) 6f else 0f)
            g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        }
        h /= 6f
        out[0] = h
        out[1] = s
        out[2] = l
    }

    private fun hslToRgb(h: Float, s: Float, l: Float, out: FloatArray) {
        if (s < 1e-6f) {
            out[0] = l
            out[1] = l
            out[2] = l
            return
        }
        val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
        val p = 2f * l - q
        out[0] = hue2rgb(p, q, h + 1f / 3f)
        out[1] = hue2rgb(p, q, h)
        out[2] = hue2rgb(p, q, h - 1f / 3f)
    }

    private fun hue2rgb(p: Float, q: Float, tIn: Float): Float {
        var t = tIn
        if (t < 0f) t += 1f
        if (t > 1f) t -= 1f
        return when {
            t < 1f / 6f -> p + (q - p) * 6f * t
            t < 0.5f -> q
            t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
            else -> p
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge0 == edge1) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

/**
 * Android Bitmap 适配辅助：解码预览/原图、与 PixelBuffer 互转及落盘保存。
 */
object ImageEditorBitmapIo {

    fun decodeSampled(file: File, maxDim: Int): Bitmap? {
        if (!file.isFile || !file.canRead()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / (sample * 2) >= maxDim || opts.outHeight / (sample * 2) >= maxDim) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        val maxSide = max(decoded.width, decoded.height)
        return if (maxSide > maxDim) {
            val scale = maxDim.toFloat() / maxSide
            val sw = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val sh = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(decoded, sw, sh, true)
            if (scaled !== decoded) decoded.recycle()
            scaled
        } else {
            if (decoded.config != Bitmap.Config.ARGB_8888) {
                val copy = decoded.copy(Bitmap.Config.ARGB_8888, false)
                decoded.recycle()
                copy
            } else {
                decoded
            }
        }
    }

    fun downscaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val maxSide = max(src.width, src.height)
        val argb = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        if (maxSide <= maxDim) return argb
        val scale = maxDim.toFloat() / maxSide
        val sw = (argb.width * scale).roundToInt().coerceAtLeast(1)
        val sh = (argb.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(argb, sw, sh, true)
    }

    fun toPixelBuffer(bitmap: Bitmap): PixelBuffer {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        val argb = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
        argb.getPixels(pixels, 0, w, 0, 0, w, h)
        if (argb !== bitmap) argb.recycle()
        return PixelBuffer(w, h, pixels)
    }

    fun toBitmap(buf: PixelBuffer): Bitmap =
        Bitmap.createBitmap(buf.pixels, buf.width, buf.height, Bitmap.Config.ARGB_8888)

    fun saveToFile(buf: PixelBuffer, outFile: File, asPng: Boolean, jpegQuality: Int = 92): File {
        outFile.parentFile?.mkdirs()
        val bmp = toBitmap(buf)
        try {
            FileOutputStream(outFile).use { fos ->
                val fmt = if (asPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val q = if (asPng) 100 else jpegQuality.coerceIn(50, 100)
                if (asPng) {
                    bmp.compress(fmt, q, fos)
                } else {
                    // JPEG 无透明通道，合成到白底避免透明区变黑
                    val opaque = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(opaque)
                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(bmp, 0f, 0f, null)
                    try {
                        opaque.compress(fmt, q, fos)
                    } finally {
                        opaque.recycle()
                    }
                }
            }
        } finally {
            bmp.recycle()
        }
        return outFile
    }

    /** 生成不覆盖原图的默认输出路径（同目录 `<原名>.edited.<ext>`）。 */
    fun defaultEditedFile(sourceFile: File): File {
        val dir = sourceFile.parentFile ?: File(".")
        val stem = sourceFile.nameWithoutExtension.ifBlank { "image" }
        val ext = sourceFile.extension.lowercase().let {
            if (it == "png") "png" else "jpg"
        }
        var candidate = File(dir, "$stem.edited.$ext")
        var idx = 2
        while (candidate.exists()) {
            candidate = File(dir, "$stem.edited.$idx.$ext")
            idx++
        }
        return candidate
    }
}
