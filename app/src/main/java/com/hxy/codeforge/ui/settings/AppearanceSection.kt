package com.hxy.codeforge.ui.settings

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf
import com.hxy.codeforge.ui.theme.BackgroundImageCache
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.theme.LocalBaseColorScheme
import com.hxy.codeforge.ui.theme.SerifBody
import com.hxy.codeforge.ui.theme.backgroundBrightnessScrim
import com.hxy.codeforge.ui.theme.parseColorSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 外观与交互独立子页：
 * - 非透视态下顶部固定实时预览卡（高清背景图 + 实时模糊/亮度 + 模拟聊天气泡与输入卡），
 *   拖动滑块或旋转选色圆盘时 60fps 实时刷新；
 * - 支持一键切换「实景透视」半屏悬浮调参，直接透视下方真实聊天页全屏壁纸与消息；
 * - 滚动容器位于本页内部（遵循 P-023），不包裹外层 AnimatedContent。
 */
@Composable
internal fun AppearancePage(
    livePeek: Boolean,
    boundedHeight: Boolean,
    onToggleLivePeek: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var copyError by remember { mutableStateOf<String?>(null) }

    val bgPath = AppSettings.backgroundImagePath.value
    val blurValue = AppSettings.backgroundBlur.intValue
    val brightnessValue = AppSettings.backgroundBrightness.intValue
    val colorOverride = AppSettings.textColorOverride.value
    val inputStyle = AppSettings.inputBoxStyle.value

    val targetLongEdge = remember(context) {
        val dm = context.resources.displayMetrics
        maxOf(dm.widthPixels, dm.heightPixels, 2560).coerceAtMost(3840)
    }
    val previewBitmap = remember(bgPath, targetLongEdge) {
        if (bgPath.isBlank()) null else BackgroundImageCache.load(bgPath, targetLongEdge)
    }
    val imageDims = remember(bgPath) { BackgroundImageCache.readDimensions(bgPath) }

    Column(modifier = if (boundedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
        if (!livePeek) {
            LiveAppearancePreviewCard(
                bitmap = previewBitmap,
                blurDp = blurValue,
                brightness = brightnessValue,
                textColorSpec = colorOverride,
                inputBoxStyle = inputStyle,
                onToggleLivePeek = onToggleLivePeek,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 10.dp),
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = tr("实景透视"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                SmallPill(label = tr("恢复全屏"), primary = true, onClick = onToggleLivePeek)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (boundedHeight) Modifier.weight(1f) else Modifier.heightIn(max = 420.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            // 背景图
            SectionTitle(tr("背景图"))
            val picker = rememberLauncherForActivityResult(
                ActivityResultContracts.PickVisualMedia(),
            ) { uri ->
                if (uri != null) {
                    scope.launch {
                        val path = copyBackgroundImage(context, uri)
                        if (path != null) {
                            AppSettings.setBackgroundImage(path)
                            copyError = null
                        } else {
                            copyError = tr("读取所选图片失败，换一张本地图片试试")
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val infoText = when {
                    bgPath.isBlank() -> ""
                    imageDims != null -> "${imageDims.first}×${imageDims.second}"
                    else -> bgPath.substringAfterLast('/')
                }
                Text(
                    text = infoText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                SmallPill(tr("选择图片")) {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
                if (bgPath.isNotBlank()) {
                    SmallPill(tr("清除")) {
                        AppSettings.setBackgroundImage("")
                        runCatching { File(bgPath).delete() }
                    }
                }
            }
            copyError?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            // 模糊 / 亮度（拖拽期间每帧更新内存态供实时预览，松手落盘）
            var blurDraft by remember { mutableFloatStateOf(blurValue.toFloat()) }
            LaunchedEffect(blurValue) {
                if (blurDraft.roundToInt() != blurValue) blurDraft = blurValue.toFloat()
            }
            Text(
                text = trf("背景模糊：{0} dp", blurDraft.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 12.dp),
            )
            Slider(
                value = blurDraft,
                onValueChange = {
                    blurDraft = it
                    AppSettings.previewBackgroundBlur(it.roundToInt())
                },
                onValueChangeFinished = { AppSettings.setBackgroundBlur(blurDraft.roundToInt()) },
                valueRange = 0f..AppSettings.BACKGROUND_BLUR_MAX.toFloat(),
                steps = AppSettings.BACKGROUND_BLUR_MAX - 1,
            )

            var brightnessDraft by remember { mutableFloatStateOf(brightnessValue.toFloat()) }
            LaunchedEffect(brightnessValue) {
                if (brightnessDraft.roundToInt() != brightnessValue) brightnessDraft = brightnessValue.toFloat()
            }
            Text(
                text = trf("背景亮度：{0}%", brightnessDraft.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Slider(
                value = brightnessDraft,
                onValueChange = {
                    brightnessDraft = it
                    AppSettings.previewBackgroundBrightness(it.roundToInt())
                },
                onValueChangeFinished = { AppSettings.setBackgroundBrightness(brightnessDraft.roundToInt()) },
                valueRange = AppSettings.BACKGROUND_BRIGHTNESS_MIN.toFloat()..AppSettings.BACKGROUND_BRIGHTNESS_MAX.toFloat(),
                steps = AppSettings.BACKGROUND_BRIGHTNESS_MAX - AppSettings.BACKGROUND_BRIGHTNESS_MIN - 1,
            )

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(vertical = 14.dp),
            )

            // 文字颜色（快捷预设 + 选色圆盘 + 明度滑条 + Hex 输入）
            SectionTitle(tr("文字颜色"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("" to tr("自动"), "#1F1E1C" to tr("深色"), "#FAF7F0" to tr("浅色")).forEach { (id, label) ->
                    ChoiceChip(label, colorOverride.equals(id, ignoreCase = true)) {
                        AppSettings.setTextColorOverride(id)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            TextColorWheelPicker(
                selectedHex = colorOverride,
                fallbackColor = LocalBaseColorScheme.current.onBackground,
                onPreviewHex = { AppSettings.previewTextColorOverride(it) },
                onCommitHex = { AppSettings.setTextColorOverride(it) },
            )

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(vertical = 14.dp),
            )

            // 输入框外观
            SectionTitle(tr("输入框外观"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "default" to tr("默认"),
                    "black" to tr("黑色"),
                    "white" to tr("白色"),
                    "clear" to tr("透明"),
                ).forEach { (id, label) ->
                    ChoiceChip(label, inputStyle == id) {
                        AppSettings.setInputBoxStyle(id)
                    }
                }
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(vertical = 14.dp),
            )

            // 系统状态栏
            SectionTitle(tr("系统状态栏"))
            val showStatusBar = AppSettings.showStatusBar.value
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { AppSettings.setShowStatusBar(!showStatusBar) }
                    .padding(vertical = 12.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = tr("显示系统状态栏"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Switch(
                    checked = showStatusBar,
                    onCheckedChange = { AppSettings.setShowStatusBar(it) },
                    colors = SwitchDefaults.colors(checkedTrackColor = Clay),
                )
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(vertical = 14.dp),
            )

            // 横屏旋转
            SectionTitle(tr("横屏旋转"))
            val rotateEnabled = AppSettings.rotateWithDevice.value
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { AppSettings.setRotateWithDevice(!rotateEnabled) }
                    .padding(vertical = 12.dp, horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = tr("横持时旋转界面"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Switch(
                    checked = rotateEnabled,
                    onCheckedChange = { AppSettings.setRotateWithDevice(it) },
                    colors = SwitchDefaults.colors(checkedTrackColor = Clay),
                )
            }
        }
    }
}

/**
 * 顶部吸顶实时预览卡：1:1 复现聊天页的背景高清图、实时模糊/亮度、文字色与输入卡样式。
 */
@Composable
private fun LiveAppearancePreviewCard(
    bitmap: Bitmap?,
    blurDp: Int,
    brightness: Int,
    textColorSpec: String,
    inputBoxStyle: String,
    onToggleLivePeek: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val base = LocalBaseColorScheme.current
    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
    val manualColor = remember(textColorSpec) { parseColorSpec(textColorSpec) }
    val chatTextColor = manualColor ?: base.onBackground
    val userBubbleBg = base.surfaceVariant.copy(alpha = if (imageBitmap != null) 0.88f else 1f)
    val userBubbleFg = manualColor ?: base.onSurface

    val (composerBg, composerBorder, composerFg) = when (inputBoxStyle) {
        "black" -> Triple(Color(0xFF131315), Color(0xFF33333A), manualColor ?: Color(0xFFECEBE7))
        "white" -> Triple(Color(0xFFFFFFFF), Color(0xFFD8D5CC), manualColor ?: Color(0xFF1F1F1D))
        "clear" -> Triple(Color.Transparent, chatTextColor.copy(alpha = 0.35f), chatTextColor)
        else -> Triple(
            base.surface.copy(alpha = if (imageBitmap != null) 0.90f else 1f),
            base.outlineVariant,
            manualColor ?: base.onSurface,
        )
    }

    Box(
        modifier = modifier
            .height(184.dp)
            .clip(RoundedCornerShape(18.dp))
            .border(1.dp, base.outlineVariant, RoundedCornerShape(18.dp))
            .background(if (imageBitmap == null) base.background else Color.Black),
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
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(backgroundBrightnessScrim(brightness)),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 模拟顶栏 + 实景透视切换
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("预览"),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = chatTextColor,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(base.surface.copy(alpha = 0.88f))
                        .border(0.8.dp, base.outlineVariant, RoundedCornerShape(12.dp))
                        .noRippleClickable(onClick = onToggleLivePeek)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = tr("实景透视"),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = Clay,
                    )
                }
            }

            // 模拟对话流（用户气泡 + 助手衬线正文）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .align(Alignment.End)
                        .clip(RoundedCornerShape(12.dp))
                        .background(userBubbleBg)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = tr("帮我检查一下当前外观配色"),
                        style = MaterialTheme.typography.bodySmall,
                        color = userBubbleFg,
                        maxLines = 1,
                    )
                }
                Text(
                    text = tr("这是一段正文文字预览。"),
                    style = SerifBody.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                    color = chatTextColor,
                    maxLines = 2,
                )
            }

            // 模拟输入卡
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(composerBg)
                    .border(1.dp, composerBorder, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("输入指令或问题…"),
                    style = MaterialTheme.typography.labelSmall,
                    color = composerFg.copy(alpha = 0.65f),
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(Clay),
                )
            }
        }
    }
}

/**
 * 零依赖纯 Compose HSV 选色圆盘：
 * - 色相(角度) × 饱和度(半径) 圆形色盘（按像素预渲染缓存，拖拽 60fps 零分配）；
 * - 下方配套明度(Value)水平渐变滑条 + 常用预设圆点 + 双向联动 `#RRGGBB` 输入框；
 * - 触摸手势在圆盘内部直接消费，防止拖拽调色时触发外层滚动容器误滑。
 */
@Composable
private fun TextColorWheelPicker(
    selectedHex: String,
    fallbackColor: Color,
    onPreviewHex: (String) -> Unit,
    onCommitHex: (String) -> Unit,
) {
    val parsed = remember(selectedHex) { parseColorSpec(selectedHex) }
    val effectiveColor = parsed ?: fallbackColor
    val initialHsv = remember(selectedHex, fallbackColor) {
        val hex = if (selectedHex.matches(Regex("^#[0-9A-Fa-f]{6}$"))) {
            selectedHex
        } else {
            colorToHex(fallbackColor)
        }
        rgbHexToHsv(hex)
    }

    var hue by remember { mutableFloatStateOf(initialHsv[0]) }
    var sat by remember { mutableFloatStateOf(initialHsv[1]) }
    var value by remember { mutableFloatStateOf(initialHsv[2]) }
    var hexDraft by remember(selectedHex) { mutableStateOf(selectedHex) }

    // 外部点击快捷色片或手动输入合法 Hex 时同步圆盘准星
    LaunchedEffect(selectedHex) {
        if (selectedHex.matches(Regex("^#[0-9A-Fa-f]{6}$"))) {
            val synced = rgbHexToHsv(selectedHex)
            hue = synced[0]
            sat = synced[1]
            value = synced[2]
        }
    }

    val wheelDiameter: Dp = 188.dp
    val wheelPx = with(LocalDensity.current) { wheelDiameter.roundToPx().coerceIn(180, 560) }
    val wheelBitmap: ImageBitmap = remember(wheelPx) {
        renderColorWheelBitmap(wheelPx).asImageBitmap()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 圆形 HSV 色盘
        Box(
            modifier = Modifier
                .size(wheelDiameter)
                .pointerInput(wheelPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        fun applyTouch(pos: Offset) {
                            val r = size.width / 2f
                            val (h, s) = wheelOffsetToHueSat(pos.x, pos.y, r, r, r)
                            hue = h
                            sat = s
                            val hex = hsvToRgbHex(h, s, value)
                            hexDraft = hex
                            onPreviewHex(hex)
                        }
                        applyTouch(down.position)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                onCommitHex(hsvToRgbHex(hue, sat, value))
                                break
                            }
                            applyTouch(change.position)
                            change.consume()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val radius = size.minDimension / 2f
                val cx = size.width / 2f
                val cy = size.height / 2f
                drawImage(
                    image = wheelBitmap,
                    dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                    filterQuality = FilterQuality.High,
                )
                // 当明度 < 1 时在圆盘上轻叠暗度映射，让盘面直接反馈当前明度
                if (value < 0.99f) {
                    drawCircle(
                        color = Color.Black.copy(alpha = (1f - value).coerceIn(0f, 0.85f)),
                        radius = radius,
                        center = Offset(cx, cy),
                    )
                }
                drawCircle(
                    color = Color.Gray.copy(alpha = 0.25f),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.5.dp.toPx()),
                )

                val (px, py) = hueSatToWheelOffset(hue, sat, cx, cy, radius - 3.dp.toPx())
                val indicatorColor = parseColorSpec(hsvToRgbHex(hue, sat, value)) ?: effectiveColor
                drawCircle(
                    color = Color.Black.copy(alpha = 0.45f),
                    radius = 12.dp.toPx(),
                    center = Offset(px, py),
                )
                drawCircle(
                    color = Color.White,
                    radius = 10.5.dp.toPx(),
                    center = Offset(px, py),
                )
                drawCircle(
                    color = indicatorColor,
                    radius = 8.dp.toPx(),
                    center = Offset(px, py),
                )
            }
        }

        // 明度渐变滑条（0% 黑 → 100% 当前色相饱和度）
        val fullValueColor = remember(hue, sat) {
            parseColorSpec(hsvToRgbHex(hue, sat, 1f)) ?: Color.White
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("选色明度"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(value * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            fun applyX(x: Float) {
                                val nextV = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                value = nextV
                                val hex = hsvToRgbHex(hue, sat, nextV)
                                hexDraft = hex
                                onPreviewHex(hex)
                            }
                            applyX(down.position.x)
                            down.consume()
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    onCommitHex(hsvToRgbHex(hue, sat, value))
                                    break
                                }
                                applyX(change.position.x)
                                change.consume()
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(14.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Brush.horizontalGradient(listOf(Color.Black, fullValueColor)))
                        .border(0.8.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(7.dp)),
                )
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val knobX = (value * size.width).coerceIn(10.dp.toPx(), size.width - 10.dp.toPx())
                    val cy = size.height / 2f
                    val knobFill = parseColorSpec(hsvToRgbHex(hue, sat, value)) ?: effectiveColor
                    drawCircle(Color.Black.copy(alpha = 0.35f), radius = 10.5.dp.toPx(), center = Offset(knobX, cy))
                    drawCircle(Color.White, radius = 9.dp.toPx(), center = Offset(knobX, cy))
                    drawCircle(knobFill, radius = 6.5.dp.toPx(), center = Offset(knobX, cy))
                }
            }
        }

        // 常用高可读性快捷色圆点
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val presets = listOf(
                "#1F1E1C",
                "#FAF7F0",
                "#D97757",
                "#F5C76B",
                "#7AD8B0",
                "#7CC4FF",
                "#FFB8C6",
            )
            presets.forEach { presetHex ->
                val c = parseColorSpec(presetHex) ?: Color.Gray
                val isSelected = selectedHex.equals(presetHex, ignoreCase = true)
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(c)
                        .border(
                            width = if (isSelected) 2.5.dp else 1.dp,
                            color = if (isSelected) Clay else MaterialTheme.colorScheme.outline,
                            shape = CircleShape,
                        )
                        .noRippleClickable {
                            val hsv = rgbHexToHsv(presetHex)
                            hue = hsv[0]
                            sat = hsv[1]
                            value = hsv[2]
                            hexDraft = presetHex
                            onCommitHex(presetHex)
                        },
                )
            }
        }

        // 当前颜色色块 + Hex 双向输入框
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(effectiveColor)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)),
            )
            OutlinedTextField(
                value = hexDraft,
                onValueChange = { raw ->
                    val v = raw.filter { it == '#' || it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.take(7)
                    hexDraft = v
                    if (v.isEmpty()) {
                        onCommitHex("")
                    } else if (v.matches(Regex("^#[0-9A-Fa-f]{6}$"))) {
                        val synced = rgbHexToHsv(v)
                        hue = synced[0]
                        sat = synced[1]
                        value = synced[2]
                        onCommitHex(v.uppercase())
                    }
                },
                label = { Text(tr("自定义颜色（#RRGGBB，留空=自动）")) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 预渲染圆形 HSV 色相-饱和度位图（带边缘抗锯齿 alpha 平滑，零外部依赖）。 */
private fun renderColorWheelBitmap(diameterPx: Int): Bitmap {
    val size = diameterPx.coerceAtLeast(64)
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(size * size)
    val cx = (size - 1) / 2f
    val cy = (size - 1) / 2f
    val radius = size / 2f
    for (y in 0 until size) {
        val dy = y - cy
        val rowOffset = y * size
        for (x in 0 until size) {
            val dx = x - cx
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist <= radius) {
                val sat = (dist / radius).coerceIn(0f, 1f)
                var deg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
                if (deg < 0f) deg += 360f
                val rgb = hsvToRgbInt(deg, sat, 1f)
                val edgeAlpha = ((radius - dist).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                pixels[rowOffset + x] = (edgeAlpha shl 24) or (rgb and 0x00FFFFFF)
            }
        }
    }
    bmp.setPixels(pixels, 0, size, 0, 0, size, size)
    return bmp
}

internal fun wheelOffsetToHueSat(
    x: Float,
    y: Float,
    cx: Float,
    cy: Float,
    radius: Float,
): Pair<Float, Float> {
    if (radius <= 0f) return 0f to 0f
    val dx = x - cx
    val dy = y - cy
    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
    val sat = (dist / radius).coerceIn(0f, 1f)
    var deg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
    if (deg < 0f) deg += 360f
    return deg % 360f to sat
}

internal fun hueSatToWheelOffset(
    hue: Float,
    sat: Float,
    cx: Float,
    cy: Float,
    radius: Float,
): Pair<Float, Float> {
    val rad = hue.toDouble() * PI / 180.0
    val r = sat.coerceIn(0f, 1f) * radius
    return (cx + (cos(rad) * r).toFloat()) to (cy + (sin(rad) * r).toFloat())
}

internal fun hsvToRgbInt(hue: Float, sat: Float, value: Float): Int {
    val h = ((hue % 360f) + 360f) % 360f
    val s = sat.coerceIn(0f, 1f)
    val v = value.coerceIn(0f, 1f)
    val c = v * s
    val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
    val m = v - c
    val (r1, g1, b1) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

internal fun hsvToRgbHex(hue: Float, sat: Float, value: Float): String {
    val rgb = hsvToRgbInt(hue, sat, value) and 0x00FFFFFF
    return "#%06X".format(rgb)
}

internal fun rgbHexToHsv(hex: String): FloatArray {
    val clean = hex.trim().removePrefix("#")
    val rgb = if (clean.length == 6) clean.toIntOrNull(16) ?: 0x1F1E1C else 0x1F1E1C
    val r = ((rgb shr 16) and 0xFF) / 255f
    val g = ((rgb shr 8) and 0xFF) / 255f
    val b = (rgb and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val h = when {
        delta == 0f -> 0f
        max == r -> 60f * (((g - b) / delta) % 6f)
        max == g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }
    val s = if (max == 0f) 0f else delta / max
    return floatArrayOf(h, s, max)
}

private fun colorToHex(color: Color): String {
    val r = (color.red * 255f).roundToInt().coerceIn(0, 255)
    val g = (color.green * 255f).roundToInt().coerceIn(0, 255)
    val b = (color.blue * 255f).roundToInt().coerceIn(0, 255)
    return "#%02X%02X%02X".format(r, g, b)
}

/**
 * 把相册原图无损复制到应用私有目录，并使用带时间戳的新文件名以彻底避免换图命中旧缓存，
 * 写入成功后再清理旧背景文件。
 */
private suspend fun copyBackgroundImage(context: Context, uri: Uri): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.filesDir, "appearance").apply { mkdirs() }
            val ext = when (context.contentResolver.getType(uri)) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                else -> "jpg"
            }
            val target = File(dir, "background_${System.currentTimeMillis()}.$ext")
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            } ?: return@runCatching null
            dir.listFiles()?.forEach { if (it != target) it.delete() }
            target.absolutePath
        }.getOrNull()
    }
