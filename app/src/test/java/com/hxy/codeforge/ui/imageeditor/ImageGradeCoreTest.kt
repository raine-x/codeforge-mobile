package com.hxy.codeforge.ui.imageeditor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ImageGradeCoreTest {

    private fun argb(r: Int, g: Int, b: Int, a: Int = 255): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun makeSplitBuffer(w: Int, h: Int, topColor: Int, bottomColor: Int): PixelBuffer {
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val c = if (y < h / 2) topColor else bottomColor
            for (x in 0 until w) {
                px[y * w + x] = c
            }
        }
        return PixelBuffer(w, h, px)
    }

    @Test
    fun selectiveUPointIsolatesSkyFromGrassViaOkLab() {
        val sky = argb(70, 150, 235)
        val grass = argb(160, 190, 60)
        val src = makeSplitBuffer(80, 80, sky, grass)

        val state = ImageEditState(
            selectivePoints = listOf(
                SelectivePoint(
                    id = 1L,
                    x = 0.5f,
                    y = 0.42f,
                    radius = 0.45f,
                    colorTolerance = 0.25f,
                    brightness = -70f,
                    saturation = 25f,
                ),
            ),
        )
        val out = ImageGradeCore.render(src, state)
        val skyAfter = out.pixels[34 * 80 + 40]
        val grassAfter = out.pixels[44 * 80 + 40]

        val skyB = skyAfter and 0xFF
        val grassG = (grassAfter ushr 8) and 0xFF
        assertTrue("Expected blue sky near control point to darken, got B=$skyB", skyB < 200)
        assertTrue("Expected green grass to remain isolated, got G=$grassG", abs(grassG - 190) <= 12)
    }

    @Test
    fun linearAndBrushRegionMasksModifyOnlyMaskedPixels() {
        val base = argb(120, 120, 120)
        val src = PixelBuffer(64, 64, IntArray(64 * 64) { base })

        val linearState = ImageEditState(
            regions = listOf(
                RegionGrade(
                    id = 1L,
                    type = RegionMaskType.LINEAR,
                    x1 = 0.5f,
                    y1 = 0f,
                    x2 = 0.5f,
                    y2 = 0.5f,
                    brightness = 60f,
                ),
            ),
        )
        val linearOut = ImageGradeCore.render(src, linearState)
        val topR = (linearOut.pixels[2 * 64 + 32] ushr 16) and 0xFF
        val botR = (linearOut.pixels[58 * 64 + 32] ushr 16) and 0xFF
        assertTrue("Top of linear gradient should brighten: topR=$topR", topR > 160)
        assertEquals("Bottom outside linear gradient should stay unchanged", 120, botR)

        val brushState = ImageEditState(
            regions = listOf(
                RegionGrade(
                    id = 2L,
                    type = RegionMaskType.BRUSH,
                    brushStrokes = listOf(listOf(Point2F(0.2f, 0.2f), Point2F(0.25f, 0.25f))),
                    brushSize = 0.08f,
                    brightness = -60f,
                ),
            ),
        )
        val brushOut = ImageGradeCore.render(src, brushState)
        val paintedR = (brushOut.pixels[14 * 64 + 14] ushr 16) and 0xFF
        val untouchedR = (brushOut.pixels[56 * 64 + 56] ushr 16) and 0xFF
        assertTrue("Painted area should darken: paintedR=$paintedR", paintedR < 90)
        assertEquals("Far corner outside brush stroke should stay unchanged", 120, untouchedR)
    }

    @Test
    fun monotoneCurveLutStaysBoundedAndMonotonic() {
        val lut = ImageGradeCore.buildMonotoneCurveLut(
            CurvesParams.DEFAULT_X,
            listOf(0.05f, 0.20f, 0.52f, 0.85f, 0.96f),
        )
        assertEquals(256, lut.size)
        for (i in 1 until lut.size) {
            assertTrue("Expected monotone non-decreasing LUT at $i: ${lut[i - 1]} -> ${lut[i]}", lut[i] >= lut[i - 1])
        }
        assertTrue("Black point lift applied", lut[0] in 11..15)
        assertTrue("White point compression applied", lut[255] in 242..247)
    }

    @Test
    fun hslBlueShiftDoesNotAffectRed() {
        val red = argb(220, 40, 40)
        val blue = argb(40, 100, 230)
        val src = makeSplitBuffer(40, 40, red, blue)
        val state = ImageEditState(
            hsl = mapOf(HslBand.BLUE to HslBandValue(hue = -40f, saturation = 20f, luminance = -45f)),
        )
        val out = ImageGradeCore.render(src, state)
        val redAfter = out.pixels[5 * 40 + 20]
        val blueAfter = out.pixels[30 * 40 + 20]
        assertEquals("Red band should stay untouched", red, redAfter)
        assertTrue("Blue band luminance should decrease", (blueAfter and 0xFF) < 210)
    }

    @Test
    fun transformCropRotateAndMaskPreviewRunCleanly() {
        val src = makeSplitBuffer(80, 40, argb(200, 100, 50), argb(50, 100, 200))
        val state = ImageEditState(
            transform = TransformParams(
                rotate90 = 90,
                straightenDeg = 5f,
                cropRect = NormalizedRect(0.1f, 0.1f, 0.9f, 0.9f),
            ),
            details = DetailsParams(structure = 35f, sharpen = 25f),
            vignette = VignetteParams(outerBrightness = -40f),
            filterPreset = FilterPreset.CINEMA,
            filterStrength = 0.8f,
        )
        val out = ImageGradeCore.render(src, state)
        assertTrue(out.width > 0 && out.height > 0)

        val maskPreview = ImageGradeCore.renderMaskPreview(
            base = src,
            point = SelectivePoint(id = 1L, x = 0.5f, y = 0.25f, radius = 0.35f),
        )
        assertEquals(src.width, maskPreview.width)
        assertEquals(src.height, maskPreview.height)
    }
}
