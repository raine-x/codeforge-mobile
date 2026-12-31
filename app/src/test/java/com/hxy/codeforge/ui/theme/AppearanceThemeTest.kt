package com.hxy.codeforge.ui.theme

import androidx.compose.ui.graphics.Color
import com.hxy.codeforge.ui.settings.hsvToRgbHex
import com.hxy.codeforge.ui.settings.hueSatToWheelOffset
import com.hxy.codeforge.ui.settings.rgbHexToHsv
import com.hxy.codeforge.ui.settings.wheelOffsetToHueSat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 守护外观背景高清采样倍率、背景亮度与 UI 主题配色隔离，以及 HSV 选色圆盘纯数学转换。
 */
class AppearanceThemeTest {

    @Test
    fun `computeBackgroundSampleSize preserves full native clarity for phone wallpapers`() {
        // 1080×2400 与 1440×3200 竖屏壁纸在 2560~3200 目标长边下绝不得降采（原 1440 阈值会误砍成 360×800）
        assertEquals(1, computeBackgroundSampleSize(1080, 2400, targetLongEdge = 2560))
        assertEquals(1, computeBackgroundSampleSize(1440, 3200, targetLongEdge = 2560))
        assertEquals(1, computeBackgroundSampleSize(2160, 3840, targetLongEdge = 2560))

        // 超大 1 亿像素原图应触发安全采样，防止 OOM，但仍保持 >= 屏幕像素
        val hugeSample = computeBackgroundSampleSize(10_000, 10_000, targetLongEdge = 2560)
        assertTrue("1 亿像素图应降采样以防 OOM，实得 $hugeSample", hugeSample >= 4)
        assertTrue("采样后长边仍应清晰", 10_000 / hugeSample >= 2500)
    }

    @Test
    fun `resolveBackgroundScheme never flips light or dark UI theme when wallpaper is set`() {
        assertNull(resolveBackgroundScheme(LightColors, hasImage = false, textColor = null))

        // 浅色主题 + 有背景图 + 自动文字色：保持浅色 surface 与浅色文字，绝不翻成深色主题
        val lightWithImg = resolveBackgroundScheme(LightColors, hasImage = true, textColor = null)
        assertNotNull(lightWithImg)
        assertEquals(Color.Transparent, lightWithImg!!.background)
        assertEquals(LightColors.surface.copy(alpha = 0.92f), lightWithImg.surface)
        assertEquals(LightColors.onSurface, lightWithImg.onSurface)

        // 深色主题 + 有背景图 + 自动文字色：保持深色 surface 与深色文字，绝不翻成浅色主题
        val darkWithImg = resolveBackgroundScheme(DarkColors, hasImage = true, textColor = null)
        assertNotNull(darkWithImg)
        assertEquals(Color.Transparent, darkWithImg!!.background)
        assertEquals(DarkColors.surface.copy(alpha = 0.92f), darkWithImg.surface)
        assertEquals(DarkColors.onSurface, darkWithImg.onSurface)

        // 手动通过选色圆盘指定文字颜色时仅覆写文字角色，保持主题表面色不变
        val customGold = Color(0xFFF5C76B)
        val lightCustomText = resolveBackgroundScheme(LightColors, hasImage = true, textColor = customGold)
        assertNotNull(lightCustomText)
        assertEquals(LightColors.surface.copy(alpha = 0.92f), lightCustomText!!.surface)
        assertEquals(customGold, lightCustomText.onBackground)
        assertEquals(customGold, lightCustomText.onSurface)
    }

    @Test
    fun `backgroundBrightnessScrim dims only image layer below 100 percent`() {
        val mid = backgroundBrightnessScrim(50)
        assertEquals(0f, mid.red, 0.001f)
        assertEquals(0.4f, mid.alpha, 0.001f)

        val min = backgroundBrightnessScrim(20)
        assertEquals(0.64f, min.alpha, 0.001f)
    }

    @Test
    fun `hsv color wheel hex round-trip and polar coordinate mapping are accurate`() {
        assertEquals("#FF0000", hsvToRgbHex(0f, 1f, 1f))
        assertEquals("#00FF00", hsvToRgbHex(120f, 1f, 1f))
        assertEquals("#0000FF", hsvToRgbHex(240f, 1f, 1f))
        assertEquals("#FFFFFF", hsvToRgbHex(0f, 0f, 1f))
        assertEquals("#000000", hsvToRgbHex(180f, 1f, 0f))

        val clayHsv = rgbHexToHsv("#D97757")
        val backHex = hsvToRgbHex(clayHsv[0], clayHsv[1], clayHsv[2])
        assertEquals("#D97757", backHex)

        // 圆心饱和度=0，右边缘(0°)饱和度=1，越界点击被夹取到 1.0
        val (_, centerSat) = wheelOffsetToHueSat(100f, 100f, 100f, 100f, 100f)
        assertEquals(0f, centerSat, 0.001f)

        val (rightHue, rightSat) = wheelOffsetToHueSat(260f, 100f, 100f, 100f, 100f)
        assertEquals(0f, rightHue, 0.5f)
        assertEquals(1f, rightSat, 0.001f)

        val (px, py) = hueSatToWheelOffset(90f, 0.5f, 100f, 100f, 100f)
        assertEquals(100f, px, 0.5f)
        assertEquals(150f, py, 0.5f)
    }
}
