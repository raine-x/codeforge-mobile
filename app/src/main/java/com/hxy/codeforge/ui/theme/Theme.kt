package com.hxy.codeforge.ui.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

/**
 * 暖米色调品牌配色体系：
 * 背景是米白（不是纯白），主色是陶土橘，文字近黑偏暖。
 * 表面层次靠「背景 → 卡片 → 灰胶囊」三级暖灰拉开，不靠阴影。
 */

// 陶土橘：主操作（发送键、链接、强调点）
val Clay = Color(0xFFD97757)
val ClayDeep = Color(0xFFB8552F)

internal val LightColors = lightColorScheme(
    primary = Clay,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF6E8DE),
    onPrimaryContainer = Color(0xFF8A4226),
    secondary = Color(0xFF6B685F),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFECE9E0),
    onSecondaryContainer = Color(0xFF3D3B35),
    background = Color(0xFFF6F4EE),
    onBackground = Color(0xFF1F1E1C),
    surface = Color(0xFFFCFBF8),
    onSurface = Color(0xFF1F1E1C),
    surfaceVariant = Color(0xFFE9E6DC),
    onSurfaceVariant = Color(0xFF6B685F),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F5EF),
    surfaceContainer = Color(0xFFF1EEE6),
    surfaceContainerHigh = Color(0xFFEAE7DE),
    surfaceContainerHighest = Color(0xFFE4E0D5),
    outline = Color(0xFFD9D5C9),
    outlineVariant = Color(0xFFE7E4DA),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFFBE9E7),
    onErrorContainer = Color(0xFF8C2F1F),
)

internal val DarkColors = darkColorScheme(
    primary = Clay,
    onPrimary = Color(0xFF2A1208),
    primaryContainer = Color(0xFF4A2A1B),
    onPrimaryContainer = Color(0xFFF6D9C8),
    secondary = Color(0xFFA8A49A),
    onSecondary = Color(0xFF26251F),
    secondaryContainer = Color(0xFF3A3936),
    onSecondaryContainer = Color(0xFFE9E6DC),
    background = Color(0xFF262524),
    onBackground = Color(0xFFF5F4EF),
    surface = Color(0xFF30302E),
    onSurface = Color(0xFFF5F4EF),
    surfaceVariant = Color(0xFF3A3936),
    onSurfaceVariant = Color(0xFFA8A49A),
    surfaceContainerLowest = Color(0xFF21201F),
    surfaceContainerLow = Color(0xFF2B2A28),
    surfaceContainer = Color(0xFF30302E),
    surfaceContainerHigh = Color(0xFF383734),
    surfaceContainerHighest = Color(0xFF42413D),
    outline = Color(0xFF4A4946),
    outlineVariant = Color(0xFF3B3A37),
    error = Color(0xFFE57A6E),
    onError = Color(0xFF3A0F09),
    errorContainer = Color(0xFF4A1710),
    onErrorContainer = Color(0xFFFFD9D3),
)

/**
 * 字体：正文用系统无衬线，展示性文本（问候语、助手回复、标题）用衬线。
 *
 * 不引入第三方字体 —— 中文衬线由系统 Noto Serif 承担，提供舒适清晰的
 * 展示阅读体验；代码与工具输出用等宽。
 */
private val AppTypography = Typography().let { base ->
    base.copy(
        bodyLarge = base.bodyLarge.copy(fontSize = 15.sp, lineHeight = 23.sp),
        bodyMedium = base.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
        bodySmall = base.bodySmall.copy(fontSize = 12.sp, lineHeight = 18.sp),
        labelSmall = base.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Medium),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.Medium),
    )
}

/** 等宽样式，供代码块与工具输出复用。 */
val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 12.5.sp,
    lineHeight = 19.sp,
)

/** 衬线展示样式：空态问候语。 */
val SerifDisplay = TextStyle(
    fontFamily = FontFamily.Serif,
    fontSize = 27.sp,
    lineHeight = 36.sp,
    fontWeight = FontWeight.Medium,
    letterSpacing = 0.2.sp,
)

/** 衬线正文：助手回复的主体文本。 */
val SerifBody = TextStyle(
    fontFamily = FontFamily.Serif,
    fontSize = 16.sp,
    lineHeight = 26.sp,
)

/** 衬线标题：抽屉大标题、Markdown 标题。 */
val SerifTitle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontSize = 26.sp,
    lineHeight = 32.sp,
    fontWeight = FontWeight.Bold,
)

/** 原始主题配色（未经背景图与手动文字色覆写），供设置弹层保持清晰可读不随背景文字色变淡。 */
val LocalBaseColorScheme = staticCompositionLocalOf { LightColors }

@Composable
fun CodeForgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val dark = when (com.hxy.codeforge.ui.settings.AppSettings.darkMode.value) {
        1 -> false
        2 -> true
        else -> darkTheme
    }
    val baseScheme = if (dark) DarkColors else LightColors
    CompositionLocalProvider(LocalBaseColorScheme provides baseScheme) {
        MaterialTheme(
            colorScheme = baseScheme,
            typography = AppTypography,
            content = content,
        )
    }
}

/** 当前背景上的手动文字颜色覆盖值（null 表示跟随用户当前主题配色）。 */
val LocalAppTextColor = staticCompositionLocalOf<Color?> { null }

/**
 * 外观背景层入口：按设备原生屏幕像素高清加载自定义背景图并应用模糊与亮度压暗。
 *
 * 关键边界：
 * - 背景亮度（`backgroundBrightness`）**仅**作用于背景图片图层本身，绝不切换全局深/浅主题或令 UI 变色；
 * - 只有用户手动指定 `textColorOverride` 时才覆写聊天文字颜色。
 */
@Composable
fun AppBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val settings = com.hxy.codeforge.ui.settings.AppSettings
    val path = settings.backgroundImagePath.value
    val blurDp = settings.backgroundBlur.intValue
    val brightness = settings.backgroundBrightness.intValue.coerceIn(0, 200)
    val overrideSpec = settings.textColorOverride.value

    val context = LocalContext.current
    val targetLongEdge = remember(context) {
        val dm = context.resources.displayMetrics
        maxOf(dm.widthPixels, dm.heightPixels, 2560).coerceAtMost(3840)
    }

    val bitmap = remember(path, targetLongEdge) {
        if (path.isBlank()) null else BackgroundImageCache.load(path, targetLongEdge)
    }
    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
    val manual = remember(overrideSpec) { parseColorSpec(overrideSpec) }

    Box(
        modifier = modifier
            .fillMaxSize()
            // 有图时垫黑底：图片加载/裁切边界处不会露出白边
            .background(if (imageBitmap == null) MaterialTheme.colorScheme.background else Color.Black),
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.High,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (blurDp > 0) Modifier.blur(blurDp.dp) else Modifier),
            )
            if (brightness != 100) {
                val scrim = backgroundBrightnessScrim(brightness)
                Box(modifier = Modifier.fillMaxSize().background(scrim))
            }
        }

        val baseScheme = MaterialTheme.colorScheme
        val scheme = remember(baseScheme, imageBitmap != null, manual) {
            resolveBackgroundScheme(
                base = baseScheme,
                hasImage = imageBitmap != null,
                textColor = manual,
            )
        }
        CompositionLocalProvider(LocalAppTextColor provides manual) {
            if (scheme != null) {
                MaterialTheme(colorScheme = scheme) { content() }
            } else {
                content()
            }
        }
    }
}

/** 仅作用于背景图片层的亮度遮罩（不作用于任何前景 UI）。 */
internal fun backgroundBrightnessScrim(brightness: Int): Color {
    val clamped = brightness.coerceIn(0, 200)
    return if (clamped < 100) {
        Color.Black.copy(alpha = (100 - clamped) / 100f * 0.8f)
    } else {
        Color.White.copy(alpha = (clamped - 100) / 100f * 0.6f)
    }
}

/**
 * 背景图与手动文字色下的配色合成：
 * - 始终继承 [base]（严格保持用户当前的深/浅主题，绝不因背景亮度而翻转全界面颜色）；
 * - 有背景图时仅将根 `background` 置透明并微调 `surface` 透明度以透出壁纸；
 * - 仅当用户手动指定 [textColor] 时覆写文字颜色角色。
 */
internal fun resolveBackgroundScheme(
    base: ColorScheme,
    hasImage: Boolean,
    textColor: Color?,
): ColorScheme? {
    if (!hasImage && textColor == null) return null
    var out = base
    if (hasImage) {
        out = out.copy(
            background = Color.Transparent,
            surface = base.surface.copy(alpha = 0.92f),
            surfaceVariant = base.surfaceVariant.copy(alpha = 0.88f),
        )
    }
    if (textColor != null) {
        out = out.copy(
            onBackground = textColor,
            onSurface = textColor,
            onSurfaceVariant = textColor.copy(alpha = 0.76f),
        )
    }
    return out
}

/** 解析 `#RRGGBB` / `#AARRGGBB` / `RRGGBB`；空串或非法值返回 null。 */
internal fun parseColorSpec(spec: String): Color? {
    val t = spec.trim().removePrefix("#")
    return when (t.length) {
        6 -> t.toLongOrNull(16)?.let { Color(0xFF000000L or it) }
        8 -> t.toLongOrNull(16)?.let { Color(it) }
        else -> null
    }
}

/**
 * 计算高清壁纸采样倍率（2 的幂）：
 * 仅当继续减半后仍不低于屏幕原生目标长边 [targetLongEdge] 时才增大 `inSampleSize`，
 * 避免 2K/1.5K 竖屏壁纸被过度降采到 360×800 后拉伸糊屏，同时拦住超大原图 OOM。
 */
internal fun computeBackgroundSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    targetLongEdge: Int,
    maxPixels: Long = 16_000_000L,
): Int {
    if (srcWidth <= 0 || srcHeight <= 0) return 1
    val safeTarget = targetLongEdge.coerceAtLeast(1080)
    var sample = 1
    val srcLong = maxOf(srcWidth, srcHeight)
    // 只有下采样后仍能覆盖完整屏幕像素（>= safeTarget）才减半
    while (srcLong / (sample * 2) >= safeTarget) {
        sample *= 2
    }
    // 防 1 亿像素原图触发 OOM：若像素总量仍超上限再保守增大采样
    while ((srcWidth.toLong() / sample) * (srcHeight.toLong() / sample) > maxPixels) {
        sample *= 2
    }
    return sample.coerceAtLeast(1)
}

/**
 * 高清背景图单实例缓存：
 * - 以 `(path, lastModified, length, targetLongEdge)` 作为完整缓存键，换图秒刷不读旧图；
 * - 强制 `ARGB_8888` + `inScaled = false` + `ExifInterface` 旋转纠偏，还原 1:1 屏幕清晰度；
 * - 供 [AppBackground] 与外观实时预览共享同一份 Bitmap，不双倍占内存。
 */
internal object BackgroundImageCache {
    private data class CacheKey(
        val path: String,
        val lastModified: Long,
        val length: Long,
        val targetLongEdge: Int,
    )

    private var cachedKey: CacheKey? = null
    private var cached: Bitmap? = null

    @Synchronized
    fun load(path: String, targetLongEdge: Int = 2560): Bitmap? {
        val file = File(path)
        if (!file.isFile) {
            cachedKey = null
            cached = null
            return null
        }
        val key = CacheKey(path, file.lastModified(), file.length(), targetLongEdge)
        if (key == cachedKey && cached?.isRecycled == false) return cached

        val decoded = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val sample = computeBackgroundSampleSize(bounds.outWidth, bounds.outHeight, targetLongEdge)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return@runCatching null
            applyExifOrientation(path, raw)
        }.getOrNull()

        cachedKey = key
        cached = decoded
        return decoded
    }

    /** 读取原图分辨率（仅读头不解码像素，用于外观页展示清晰度信息）。 */
    fun readDimensions(path: String): Pair<Int, Int>? = runCatching {
        if (path.isBlank() || !File(path).isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val exifOrientation = runCatching {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        if (exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE
        ) {
            bounds.outHeight to bounds.outWidth
        } else {
            bounds.outWidth to bounds.outHeight
        }
    }.getOrNull()

    private fun applyExifOrientation(path: String, src: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
            else -> return src
        }
        return runCatching {
            val transformed = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            if (transformed !== src) src.recycle()
            transformed
        }.getOrDefault(src)
    }
}
