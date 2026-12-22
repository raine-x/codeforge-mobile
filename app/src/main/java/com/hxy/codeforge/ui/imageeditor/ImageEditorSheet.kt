package com.hxy.codeforge.ui.imageeditor

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.hxy.codeforge.ui.common.SyncDialogStatusBar
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.theme.Clay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class EditorTab(val label: String) {
    TUNE("精调"),
    SELECTIVE("划区"),
    HSL("HSL"),
    CURVES("曲线"),
    DETAILS("细节"),
    FILTER("滤镜"),
    CROP("构图"),
}

private enum class TuneField(val label: String) {
    EXPOSURE("曝光"),
    BRIGHTNESS("亮度"),
    CONTRAST("对比度"),
    AMBIANCE("氛围"),
    HIGHLIGHTS("高光"),
    SHADOWS("阴影"),
    SATURATION("饱和度"),
    VIBRANCE("自然饱和"),
    WARMTH("色温"),
    TINT("色调"),
}

private enum class SelectiveSubMode(val label: String) {
    UPOINT("控制点"),
    LINEAR("渐变"),
    RADIAL("径向"),
    RECT("矩形"),
    BRUSH("画笔"),
}

private enum class LocalParam(val label: String) {
    BRIGHTNESS("亮度"),
    CONTRAST("对比度"),
    SATURATION("饱和度"),
    WARMTH("色温"),
    STRUCTURE("结构"),
    RADIUS("范围"),
    TOLERANCE("锁色"),
    BLUR("虚化"),
    MOSAIC("马赛克"),
}

/**
 * 全屏暗房式 Snapseed 级图片精修弹层（零第三方依赖，纯 Compose + `ImageGradeCore`）。
 *
 * 支持：
 * - 全局精调、Snapseed 控制点（U-Point OKLab 自动贴边）、渐变/径向/矩形/画笔划区调色与局部虚化/马赛克、
 *   8 色相 HSL、4 通道单调样条曲线、突出细节与暗角、9 套预设滤镜、比例裁剪与自由角度扶正；
 * - 红膜选区实时可视化、按住对比原图、撤销/重做栈、全分辨率导出保存（另存新图 / 覆盖原图 / 装入对话附件）。
 */
@Composable
fun ImageEditorDialog(
    sourceFile: File? = null,
    sourceBitmap: Bitmap? = null,
    onDismiss: () -> Unit,
    onSaved: (savedFile: File, attachToChat: Boolean) -> Unit = { _, _ -> },
    canAttachToChat: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 预览缓冲区（最长边 960px，保证滑块拖拽毫秒级反馈）
    var previewSource by remember { mutableStateOf<PixelBuffer?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var originalPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }

    // 撤销 / 重做历史栈
    var editState by remember { mutableStateOf(ImageEditState()) }
    val undoStack = remember { mutableStateListOf<ImageEditState>() }
    val redoStack = remember { mutableStateListOf<ImageEditState>() }

    fun pushState(next: ImageEditState, recordUndo: Boolean = true) {
        if (next == editState) return
        if (recordUndo) {
            undoStack.add(editState)
            if (undoStack.size > 30) undoStack.removeAt(0)
            redoStack.clear()
        }
        editState = next
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.add(editState)
        editState = undoStack.removeAt(undoStack.lastIndex)
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack.add(editState)
        editState = redoStack.removeAt(redoStack.lastIndex)
    }

    // 界面子状态
    var activeTab by remember { mutableStateOf(EditorTab.TUNE) }
    var activeTuneField by remember { mutableStateOf(TuneField.AMBIANCE) }
    var selectiveSubMode by remember { mutableStateOf(SelectiveSubMode.UPOINT) }
    var selectedPointId by remember { mutableStateOf<Long?>(null) }
    var selectedRegionId by remember { mutableStateOf<Long?>(null) }
    var activeLocalParam by remember { mutableStateOf(LocalParam.BRIGHTNESS) }
    var showMaskOverlay by remember { mutableStateOf(false) }
    var compareOriginal by remember { mutableStateOf(false) }
    var activeHslBand by remember { mutableStateOf(HslBand.BLUE) }
    var activeCurveChannel by remember { mutableStateOf(CurveChannel.RGB) }
    var nextId by remember { mutableLongStateOf(1L) }

    // 解码预览源图
    LaunchedEffect(sourceFile, sourceBitmap) {
        loading = true
        loadError = null
        val loaded = withContext(Dispatchers.IO) {
            val bmp = when {
                sourceFile != null -> ImageEditorBitmapIo.decodeSampled(sourceFile, 960)
                sourceBitmap != null -> ImageEditorBitmapIo.downscaleBitmap(sourceBitmap, 960)
                else -> null
            } ?: return@withContext null
            val buf = ImageEditorBitmapIo.toPixelBuffer(bmp)
            val origBmp = ImageEditorBitmapIo.toBitmap(buf)
            if (sourceFile != null) bmp.recycle()
            buf to origBmp
        }
        if (loaded == null) {
            loadError = tr("无法读取该图片文件")
        } else {
            previewSource = loaded.first
            originalPreviewBitmap = loaded.second
            previewBitmap = loaded.second
        }
        loading = false
    }

    DisposableEffect(Unit) {
        onDispose {
            // 仅清掉不再引用的引用，交由 GC 回收
            previewSource = null
        }
    }

    // 异步实时渲染预览（轻微防抖 16ms 避免连续拖拽掉帧）
    LaunchedEffect(
        previewSource,
        editState,
        activeTab,
        showMaskOverlay,
        selectedPointId,
        selectedRegionId,
        compareOriginal,
    ) {
        val src = previewSource ?: return@LaunchedEffect
        if (compareOriginal) {
            previewBitmap = originalPreviewBitmap
            return@LaunchedEffect
        }
        delay(16)
        val rendered = withContext(Dispatchers.Default) {
            // 构图页实时展示裁剪框叠加，先不把画面裁掉，切出构图页或保存时应用裁剪
            val applyCropNow = activeTab != EditorTab.CROP
            var outBuf = ImageGradeCore.render(src, editState, applyCropAndRotate = applyCropNow)
            if (showMaskOverlay && activeTab == EditorTab.SELECTIVE) {
                val activePt = editState.selectivePoints.firstOrNull { it.id == selectedPointId }
                val activeReg = editState.regions.firstOrNull { it.id == selectedRegionId }
                outBuf = ImageGradeCore.renderMaskPreview(
                    base = outBuf,
                    point = if (selectiveSubMode == SelectiveSubMode.UPOINT) activePt else null,
                    region = if (selectiveSubMode != SelectiveSubMode.UPOINT) activeReg else null,
                )
            }
            ImageEditorBitmapIo.toBitmap(outBuf)
        }
        previewBitmap = rendered
    }

    fun performSave(overwriteOriginal: Boolean, attachToChat: Boolean) {
        if (saving) return
        saving = true
        showSaveDialog = false
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    // 全分辨率解码并执行完整非破坏性管线
                    val fullBmp = when {
                        sourceFile != null -> ImageEditorBitmapIo.decodeSampled(sourceFile, 4096)
                        sourceBitmap != null -> sourceBitmap
                        else -> null
                    } ?: error("无法读取原图")
                    val fullBuf = ImageEditorBitmapIo.toPixelBuffer(fullBmp)
                    if (sourceFile != null) fullBmp.recycle()
                    val rendered = ImageGradeCore.render(fullBuf, editState, applyCropAndRotate = true)
                    val targetFile = when {
                        overwriteOriginal && sourceFile != null -> sourceFile
                        sourceFile != null -> ImageEditorBitmapIo.defaultEditedFile(sourceFile)
                        else -> File(context.cacheDir, "edited_${System.currentTimeMillis()}.jpg")
                    }
                    val asPng = targetFile.extension.equals("png", ignoreCase = true)
                    ImageEditorBitmapIo.saveToFile(rendered, targetFile, asPng = asPng, jpegQuality = 93)
                }.getOrNull()
            }
            saving = false
            if (saved != null) {
                onSaved(saved, attachToChat)
                onDismiss()
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !saving,
            dismissOnClickOutside = false,
        ),
    ) {
        SyncDialogStatusBar()
        val darkBg = Color(0xFF121211)
        val panelBg = Color(0xFF1C1B19)
        val panelBorder = Color(0xFF2D2B27)
        val textPrimary = Color(0xFFF4F1EA)
        val textSecondary = Color(0xFFA8A297)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(darkBg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // 顶部操作栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DarkIconChip(text = tr("关闭"), onClick = onDismiss)
                Spacer(Modifier.weight(1f))
                DarkIconChip(
                    text = tr("撤销"),
                    enabled = undoStack.isNotEmpty(),
                    onClick = { undo() },
                )
                DarkIconChip(
                    text = tr("重做"),
                    enabled = redoStack.isNotEmpty(),
                    onClick = { redo() },
                )
                DarkIconChip(
                    text = if (compareOriginal) tr("原图中") else tr("对比"),
                    highlighted = compareOriginal,
                    onClick = { compareOriginal = !compareOriginal },
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (saving) Clay.copy(alpha = 0.5f) else Clay)
                        .noRippleClickable(enabled = !saving && !loading && loadError == null) {
                            showSaveDialog = true
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = if (saving) tr("导出中…") else tr("保存"),
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // 中央画布与交互叠加层
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> CircularProgressIndicator(color = Clay, strokeWidth = 2.5.dp)
                    loadError != null -> Text(loadError!!, color = textSecondary, fontSize = 14.sp)
                    previewBitmap != null -> {
                        val bmp = previewBitmap!!
                        InteractiveEditorCanvas(
                            bitmap = bmp,
                            activeTab = activeTab,
                            selectiveSubMode = selectiveSubMode,
                            editState = editState,
                            selectedPointId = selectedPointId,
                            selectedRegionId = selectedRegionId,
                            onAddOrSelectPoint = { nx, ny ->
                                val hit = editState.selectivePoints.minByOrNull {
                                    hypot((it.x - nx).toDouble(), (it.y - ny).toDouble())
                                }
                                if (hit != null && hypot((hit.x - nx).toDouble(), (hit.y - ny).toDouble()) < 0.08) {
                                    selectedPointId = hit.id
                                } else if (editState.selectivePoints.size < 8) {
                                    val id = nextId++
                                    val pt = SelectivePoint(id = id, x = nx, y = ny, brightness = 0f)
                                    pushState(editState.copy(selectivePoints = editState.selectivePoints + pt))
                                    selectedPointId = id
                                }
                            },
                            onDragPoint = { id, nx, ny ->
                                editState = editState.copy(
                                    selectivePoints = editState.selectivePoints.map {
                                        if (it.id == id) it.copy(x = nx, y = ny) else it
                                    },
                                )
                            },
                            onEnsureRegionAndUpdate = { updater ->
                                val targetType = when (selectiveSubMode) {
                                    SelectiveSubMode.LINEAR -> RegionMaskType.LINEAR
                                    SelectiveSubMode.RADIAL -> RegionMaskType.RADIAL
                                    SelectiveSubMode.RECT -> RegionMaskType.RECT
                                    SelectiveSubMode.BRUSH -> RegionMaskType.BRUSH
                                    SelectiveSubMode.UPOINT -> RegionMaskType.LINEAR
                                }
                                val existing = editState.regions.firstOrNull { it.id == selectedRegionId && it.type == targetType }
                                    ?: editState.regions.lastOrNull { it.type == targetType }
                                if (existing == null) {
                                    val id = nextId++
                                    val created = updater(RegionGrade(id = id, type = targetType))
                                    pushState(editState.copy(regions = editState.regions + created))
                                    selectedRegionId = id
                                } else {
                                    selectedRegionId = existing.id
                                    editState = editState.copy(
                                        regions = editState.regions.map {
                                            if (it.id == existing.id) updater(it) else it
                                        },
                                    )
                                }
                            },
                            onUpdateCropRect = { rect ->
                                editState = editState.copy(
                                    transform = editState.transform.copy(cropRect = rect),
                                )
                            },
                        )
                    }
                }
            }

            // 底部精修控制面板
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(panelBg)
                    .border(width = 0.5.dp, color = panelBorder),
            ) {
                when (activeTab) {
                    EditorTab.TUNE -> TuneControlPanel(
                        tune = editState.tune,
                        activeField = activeTuneField,
                        onSelectField = { activeTuneField = it },
                        onChange = { nextTune -> editState = editState.copy(tune = nextTune) },
                        onChangeFinished = { pushState(editState, recordUndo = true) },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )

                    EditorTab.SELECTIVE -> SelectiveControlPanel(
                        subMode = selectiveSubMode,
                        onSubModeChange = { mode ->
                            selectiveSubMode = mode
                            if (mode != SelectiveSubMode.UPOINT) {
                                val targetType = when (mode) {
                                    SelectiveSubMode.LINEAR -> RegionMaskType.LINEAR
                                    SelectiveSubMode.RADIAL -> RegionMaskType.RADIAL
                                    SelectiveSubMode.RECT -> RegionMaskType.RECT
                                    SelectiveSubMode.BRUSH -> RegionMaskType.BRUSH
                                    SelectiveSubMode.UPOINT -> RegionMaskType.LINEAR
                                }
                                val existing = editState.regions.lastOrNull { it.type == targetType }
                                if (existing != null) {
                                    selectedRegionId = existing.id
                                } else {
                                    val id = nextId++
                                    val created = RegionGrade(id = id, type = targetType)
                                    pushState(editState.copy(regions = editState.regions + created))
                                    selectedRegionId = id
                                }
                            } else if (selectedPointId == null && editState.selectivePoints.isNotEmpty()) {
                                selectedPointId = editState.selectivePoints.last().id
                            }
                        },
                        points = editState.selectivePoints,
                        selectedPointId = selectedPointId,
                        onSelectPoint = { selectedPointId = it },
                        onAddPointCenter = {
                            if (editState.selectivePoints.size < 8) {
                                val id = nextId++
                                val pt = SelectivePoint(id = id, x = 0.5f, y = 0.5f)
                                pushState(editState.copy(selectivePoints = editState.selectivePoints + pt))
                                selectedPointId = id
                            }
                        },
                        onDeletePoint = { id ->
                            val rem = editState.selectivePoints.filterNot { it.id == id }
                            pushState(editState.copy(selectivePoints = rem))
                            selectedPointId = rem.lastOrNull()?.id
                        },
                        onUpdatePoint = { updated ->
                            editState = editState.copy(
                                selectivePoints = editState.selectivePoints.map { if (it.id == updated.id) updated else it },
                            )
                        },
                        regions = editState.regions,
                        selectedRegionId = selectedRegionId,
                        onDeleteRegion = { id ->
                            val rem = editState.regions.filterNot { it.id == id }
                            pushState(editState.copy(regions = rem))
                            selectedRegionId = rem.lastOrNull()?.id
                        },
                        onUpdateRegion = { updated ->
                            editState = editState.copy(
                                regions = editState.regions.map { if (it.id == updated.id) updated else it },
                            )
                        },
                        activeParam = activeLocalParam,
                        onSelectParam = { activeLocalParam = it },
                        showMaskOverlay = showMaskOverlay,
                        onToggleMaskOverlay = { showMaskOverlay = !showMaskOverlay },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )

                    EditorTab.HSL -> HslControlPanel(
                        hsl = editState.hsl,
                        activeBand = activeHslBand,
                        onSelectBand = { activeHslBand = it },
                        onUpdateBand = { band, value ->
                            editState = editState.copy(hsl = editState.hsl + (band to value))
                        },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )

                    EditorTab.CURVES -> CurvesControlPanel(
                        curves = editState.curves,
                        channel = activeCurveChannel,
                        onSelectChannel = { activeCurveChannel = it },
                        onChangeCurves = { next -> editState = editState.copy(curves = next) },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )

                    EditorTab.DETAILS -> DetailsVignettePanel(
                        details = editState.details,
                        vignette = editState.vignette,
                        onChangeDetails = { editState = editState.copy(details = it) },
                        onChangeVignette = { editState = editState.copy(vignette = it) },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )

                    EditorTab.FILTER -> FilterPresetPanel(
                        preset = editState.filterPreset,
                        strength = editState.filterStrength,
                        onSelectPreset = { p -> pushState(editState.copy(filterPreset = p)) },
                        onChangeStrength = { s -> editState = editState.copy(filterStrength = s) },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )

                    EditorTab.CROP -> CropTransformPanel(
                        transform = editState.transform,
                        onChange = { next -> editState = editState.copy(transform = next) },
                        onResetAll = {
                            pushState(ImageEditState())
                            selectedPointId = null
                            selectedRegionId = null
                        },
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                    )
                }

                HorizontalDivider(color = panelBorder)

                // 底部主工具栏（7 大专业模块）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EditorTab.entries.forEach { tab ->
                        val selected = tab == activeTab
                        val hasEdits = when (tab) {
                            EditorTab.TUNE -> !editState.tune.isNeutral()
                            EditorTab.SELECTIVE -> editState.selectivePoints.any { !it.isNeutral() } || editState.regions.any { !it.isNeutral() }
                            EditorTab.HSL -> editState.hsl.values.any { !it.isNeutral() }
                            EditorTab.CURVES -> !editState.curves.isNeutral()
                            EditorTab.DETAILS -> !editState.details.isNeutral() || !editState.vignette.isNeutral()
                            EditorTab.FILTER -> editState.filterPreset != FilterPreset.NONE
                            EditorTab.CROP -> !editState.transform.isNeutral()
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) Clay else Color(0xFF282623))
                                .noRippleClickable { activeTab = tab }
                                .padding(horizontal = 13.dp, vertical = 7.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = tr(tab.label),
                                    color = if (selected) Color.White else textPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                if (hasEdits && !selected) {
                                    Box(
                                        modifier = Modifier
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(Clay),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showSaveDialog) {
            AlertDialog(
                onDismissRequest = { showSaveDialog = false },
                title = { Text(tr("保存精修图片")) },
                text = {
                    Text(
                        if (sourceFile != null) {
                            tr("默认另存为同目录新文件，保留原图；也可覆盖原图或直接装入对话附件。")
                        } else {
                            tr("将导出全分辨率精修结果。")
                        },
                    )
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (canAttachToChat) {
                            TextButton(onClick = { performSave(overwriteOriginal = false, attachToChat = true) }) {
                                Text(tr("保存并发送"), color = Clay)
                            }
                        }
                        TextButton(onClick = { performSave(overwriteOriginal = false, attachToChat = false) }) {
                            Text(tr("另存新图"), color = Clay)
                        }
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (sourceFile != null && sourceFile.canWrite()) {
                            TextButton(onClick = { performSave(overwriteOriginal = true, attachToChat = false) }) {
                                Text(tr("覆盖原图"))
                            }
                        }
                        TextButton(onClick = { showSaveDialog = false }) {
                            Text(tr("取消"))
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun DarkIconChip(
    text: String,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(
                when {
                    highlighted -> Clay.copy(alpha = 0.35f)
                    enabled -> Color(0xFF282623)
                    else -> Color(0xFF1D1C1A)
                },
            )
            .noRippleClickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            color = when {
                highlighted -> Clay
                enabled -> Color(0xFFF4F1EA)
                else -> Color(0xFF66625B)
            },
            fontSize = 12.sp,
        )
    }
}

/**
 * 图像画布 + 手势映射层：精确计算 `ContentScale.Fit` 后的图像显示矩形，
 * 支持控制点点击/拖动、线性渐变起止拖拽、径向/矩形手柄拖拽、手指画笔涂抹与裁剪框拖拽。
 */
@Composable
private fun InteractiveEditorCanvas(
    bitmap: Bitmap,
    activeTab: EditorTab,
    selectiveSubMode: SelectiveSubMode,
    editState: ImageEditState,
    selectedPointId: Long?,
    selectedRegionId: Long?,
    onAddOrSelectPoint: (Float, Float) -> Unit,
    onDragPoint: (Long, Float, Float) -> Unit,
    onEnsureRegionAndUpdate: ((RegionGrade) -> RegionGrade) -> Unit,
    onUpdateCropRect: (NormalizedRect) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val boxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boxH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val imgAspect = bitmap.width.toFloat() / bitmap.height.toFloat().coerceAtLeast(1f)
        val boxAspect = boxW / boxH
        val dispW: Float
        val dispH: Float
        if (imgAspect > boxAspect) {
            dispW = boxW
            dispH = boxW / imgAspect
        } else {
            dispH = boxH
            dispW = boxH * imgAspect
        }
        val offsetX = (boxW - dispW) * 0.5f
        val offsetY = (boxH - dispH) * 0.5f

        fun toNorm(pos: Offset): Point2F = Point2F(
            ((pos.x - offsetX) / dispW).coerceIn(0f, 1f),
            ((pos.y - offsetY) / dispH).coerceIn(0f, 1f),
        )

        fun toScreen(nx: Float, ny: Float): Offset =
            Offset(offsetX + nx * dispW, offsetY + ny * dispH)

        var draggingHandle by remember { mutableIntStateOf(-1) }
        var draggingPointId by remember { mutableStateOf<Long?>(null) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(activeTab, selectiveSubMode, editState.selectivePoints, selectedPointId, selectedRegionId, dispW, dispH) {
                    if (activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.UPOINT) {
                        detectTapGestures { pos ->
                            val n = toNorm(pos)
                            onAddOrSelectPoint(n.x, n.y)
                        }
                    }
                }
                .pointerInput(activeTab, selectiveSubMode, editState, selectedPointId, selectedRegionId, dispW, dispH) {
                    detectDragGestures(
                        onDragStart = { start ->
                            val n = toNorm(start)
                            when {
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.UPOINT -> {
                                    val hit = editState.selectivePoints.minByOrNull {
                                        hypot((it.x - n.x).toDouble(), (it.y - n.y).toDouble())
                                    }
                                    draggingPointId = if (hit != null && hypot((hit.x - n.x).toDouble(), (hit.y - n.y).toDouble()) < 0.12) {
                                        hit.id
                                    } else {
                                        selectedPointId
                                    }
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.BRUSH -> {
                                    onEnsureRegionAndUpdate { reg ->
                                        reg.copy(brushStrokes = reg.brushStrokes + listOf(listOf(n)))
                                    }
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.LINEAR -> {
                                    val reg = editState.regions.firstOrNull { it.id == selectedRegionId }
                                    draggingHandle = if (reg != null) {
                                        val d1 = hypot((reg.x1 - n.x).toDouble(), (reg.y1 - n.y).toDouble())
                                        val d2 = hypot((reg.x2 - n.x).toDouble(), (reg.y2 - n.y).toDouble())
                                        if (d1 <= d2) 1 else 2
                                    } else 1
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.RECT -> {
                                    val reg = editState.regions.firstOrNull { it.id == selectedRegionId }
                                    draggingHandle = if (reg != null) {
                                        val d1 = hypot((reg.x1 - n.x).toDouble(), (reg.y1 - n.y).toDouble())
                                        val d2 = hypot((reg.x2 - n.x).toDouble(), (reg.y2 - n.y).toDouble())
                                        if (d1 <= d2) 1 else 2
                                    } else 2
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.RADIAL -> {
                                    draggingHandle = 1
                                }
                                activeTab == EditorTab.CROP -> {
                                    val r = editState.transform.cropRect
                                    val dTL = hypot((r.left - n.x).toDouble(), (r.top - n.y).toDouble())
                                    val dBR = hypot((r.right - n.x).toDouble(), (r.bottom - n.y).toDouble())
                                    val dTR = hypot((r.right - n.x).toDouble(), (r.top - n.y).toDouble())
                                    val dBL = hypot((r.left - n.x).toDouble(), (r.bottom - n.y).toDouble())
                                    val best = minOf(dTL, dBR, dTR, dBL)
                                    draggingHandle = when (best) {
                                        dTL -> 1
                                        dTR -> 2
                                        dBL -> 3
                                        else -> 4
                                    }
                                }
                            }
                        },
                        onDrag = { change, _ ->
                            val n = toNorm(change.position)
                            when {
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.UPOINT -> {
                                    draggingPointId?.let { id -> onDragPoint(id, n.x, n.y) }
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.BRUSH -> {
                                    onEnsureRegionAndUpdate { reg ->
                                        val strokes = reg.brushStrokes
                                        if (strokes.isEmpty()) {
                                            reg.copy(brushStrokes = listOf(listOf(n)))
                                        } else {
                                            val last = strokes.last()
                                            val prev = last.lastOrNull()
                                            if (prev == null || hypot((prev.x - n.x).toDouble(), (prev.y - n.y).toDouble()) > 0.012) {
                                                reg.copy(brushStrokes = strokes.dropLast(1) + listOf(last + n))
                                            } else reg
                                        }
                                    }
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.LINEAR -> {
                                    onEnsureRegionAndUpdate { reg ->
                                        if (draggingHandle == 1) reg.copy(x1 = n.x, y1 = n.y) else reg.copy(x2 = n.x, y2 = n.y)
                                    }
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.RADIAL -> {
                                    onEnsureRegionAndUpdate { reg -> reg.copy(x1 = n.x, y1 = n.y) }
                                }
                                activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.RECT -> {
                                    onEnsureRegionAndUpdate { reg ->
                                        if (draggingHandle == 1) reg.copy(x1 = n.x, y1 = n.y) else reg.copy(x2 = n.x, y2 = n.y)
                                    }
                                }
                                activeTab == EditorTab.CROP -> {
                                    val cur = editState.transform.cropRect
                                    val minSpan = 0.1f
                                    val next = when (draggingHandle) {
                                        1 -> cur.copy(left = n.x.coerceAtMost(cur.right - minSpan), top = n.y.coerceAtMost(cur.bottom - minSpan))
                                        2 -> cur.copy(right = n.x.coerceAtLeast(cur.left + minSpan), top = n.y.coerceAtMost(cur.bottom - minSpan))
                                        3 -> cur.copy(left = n.x.coerceAtMost(cur.right - minSpan), bottom = n.y.coerceAtLeast(cur.top + minSpan))
                                        else -> cur.copy(right = n.x.coerceAtLeast(cur.left + minSpan), bottom = n.y.coerceAtLeast(cur.top + minSpan))
                                    }
                                    onUpdateCropRect(next)
                                }
                            }
                        },
                        onDragEnd = {
                            draggingHandle = -1
                            draggingPointId = null
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = tr("图片精修预览"),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )

            // 交互叠加绘制层（控制点 / 渐变手柄 / 选区轮廓 / 三分线裁剪框）
            Canvas(modifier = Modifier.fillMaxSize()) {
                val dash = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
                if (activeTab == EditorTab.SELECTIVE && selectiveSubMode == SelectiveSubMode.UPOINT) {
                    val minDisp = min(dispW, dispH)
                    editState.selectivePoints.forEach { pt ->
                        val c = toScreen(pt.x, pt.y)
                        val active = pt.id == selectedPointId
                        if (active) {
                            drawCircle(
                                color = Clay.copy(alpha = 0.85f),
                                radius = pt.radius * minDisp,
                                center = c,
                                style = Stroke(width = 2.5f, pathEffect = dash),
                            )
                        }
                        drawCircle(
                            color = if (active) Clay else Color.White.copy(alpha = 0.85f),
                            radius = if (active) 16f else 11f,
                            center = c,
                        )
                        drawCircle(
                            color = Color.Black.copy(alpha = 0.7f),
                            radius = if (active) 16f else 11f,
                            center = c,
                            style = Stroke(width = 3f),
                        )
                    }
                } else if (activeTab == EditorTab.SELECTIVE) {
                    val reg = editState.regions.firstOrNull { it.id == selectedRegionId }
                    if (reg != null) {
                        when (reg.type) {
                            RegionMaskType.LINEAR -> {
                                val p1 = toScreen(reg.x1, reg.y1)
                                val p2 = toScreen(reg.x2, reg.y2)
                                drawLine(Clay, p1, p2, strokeWidth = 3f, pathEffect = dash)
                                drawCircle(Clay, radius = 14f, center = p1)
                                drawCircle(Color.White, radius = 14f, center = p2)
                            }
                            RegionMaskType.RADIAL -> {
                                val c = toScreen(reg.x1, reg.y1)
                                val rx = reg.rx * dispW
                                val ry = reg.ry * dispH
                                drawOval(
                                    color = Clay,
                                    topLeft = Offset(c.x - rx, c.y - ry),
                                    size = Size(rx * 2f, ry * 2f),
                                    style = Stroke(width = 3f, pathEffect = dash),
                                )
                                drawCircle(Clay, radius = 13f, center = c)
                            }
                            RegionMaskType.RECT -> {
                                val x0 = min(reg.x1, reg.x2)
                                val x1 = max(reg.x1, reg.x2)
                                val y0 = min(reg.y1, reg.y2)
                                val y1 = max(reg.y1, reg.y2)
                                val tl = toScreen(x0, y0)
                                val br = toScreen(x1, y1)
                                drawRect(
                                    color = Clay,
                                    topLeft = tl,
                                    size = Size(br.x - tl.x, br.y - tl.y),
                                    style = Stroke(width = 3f, pathEffect = dash),
                                )
                                drawCircle(Clay, radius = 12f, center = tl)
                                drawCircle(Clay, radius = 12f, center = br)
                            }
                            RegionMaskType.BRUSH -> {
                                val strokePx = (reg.brushSize * min(dispW, dispH) * 2f).coerceAtLeast(8f)
                                reg.brushStrokes.forEach { stroke ->
                                    if (stroke.size == 1) {
                                        drawCircle(Color(0x55EF4444), radius = strokePx * 0.5f, center = toScreen(stroke[0].x, stroke[0].y))
                                    } else if (stroke.size > 1) {
                                        val path = Path().apply {
                                            val first = toScreen(stroke[0].x, stroke[0].y)
                                            moveTo(first.x, first.y)
                                            stroke.drop(1).forEach { pt ->
                                                val s = toScreen(pt.x, pt.y)
                                                lineTo(s.x, s.y)
                                            }
                                        }
                                        drawPath(path, Color(0x44EF4444), style = Stroke(width = strokePx, cap = StrokeCap.Round))
                                    }
                                }
                            }
                        }
                    }
                } else if (activeTab == EditorTab.CROP) {
                    val r = editState.transform.cropRect
                    val tl = toScreen(r.left, r.top)
                    val br = toScreen(r.right, r.bottom)
                    val cw = br.x - tl.x
                    val ch = br.y - tl.y
                    // 外部压暗遮罩
                    val scrim = Color.Black.copy(alpha = 0.52f)
                    drawRect(scrim, Offset(offsetX, offsetY), Size(dispW, (tl.y - offsetY).coerceAtLeast(0f)))
                    drawRect(scrim, Offset(offsetX, br.y), Size(dispW, (offsetY + dispH - br.y).coerceAtLeast(0f)))
                    drawRect(scrim, Offset(offsetX, tl.y), Size((tl.x - offsetX).coerceAtLeast(0f), ch))
                    drawRect(scrim, Offset(br.x, tl.y), Size((offsetX + dispW - br.x).coerceAtLeast(0f), ch))
                    // 裁剪外框与三分线网格
                    drawRect(Color.White, tl, Size(cw, ch), style = Stroke(width = 3f))
                    for (k in 1..2) {
                        val gx = tl.x + cw * k / 3f
                        val gy = tl.y + ch * k / 3f
                        drawLine(Color.White.copy(alpha = 0.45f), Offset(gx, tl.y), Offset(gx, br.y), strokeWidth = 1.5f)
                        drawLine(Color.White.copy(alpha = 0.45f), Offset(tl.x, gy), Offset(br.x, gy), strokeWidth = 1.5f)
                    }
                    listOf(tl, Offset(br.x, tl.y), Offset(tl.x, br.y), br).forEach { corner ->
                        drawCircle(Clay, radius = 12f, center = corner)
                    }
                }
            }
        }
    }
}

@Composable
private fun TuneControlPanel(
    tune: TuneParams,
    activeField: TuneField,
    onSelectField: (TuneField) -> Unit,
    onChange: (TuneParams) -> Unit,
    onChangeFinished: () -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    fun valueOf(f: TuneField): Float = when (f) {
        TuneField.EXPOSURE -> tune.exposure
        TuneField.BRIGHTNESS -> tune.brightness
        TuneField.CONTRAST -> tune.contrast
        TuneField.AMBIANCE -> tune.ambiance
        TuneField.HIGHLIGHTS -> tune.highlights
        TuneField.SHADOWS -> tune.shadows
        TuneField.SATURATION -> tune.saturation
        TuneField.VIBRANCE -> tune.vibrance
        TuneField.WARMTH -> tune.warmth
        TuneField.TINT -> tune.tint
    }

    fun setField(f: TuneField, v: Float): TuneParams = when (f) {
        TuneField.EXPOSURE -> tune.copy(exposure = v)
        TuneField.BRIGHTNESS -> tune.copy(brightness = v)
        TuneField.CONTRAST -> tune.copy(contrast = v)
        TuneField.AMBIANCE -> tune.copy(ambiance = v)
        TuneField.HIGHLIGHTS -> tune.copy(highlights = v)
        TuneField.SHADOWS -> tune.copy(shadows = v)
        TuneField.SATURATION -> tune.copy(saturation = v)
        TuneField.VIBRANCE -> tune.copy(vibrance = v)
        TuneField.WARMTH -> tune.copy(warmth = v)
        TuneField.TINT -> tune.copy(tint = v)
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        LabeledSliderRow(
            label = tr(activeField.label),
            value = valueOf(activeField),
            range = -100f..100f,
            onValueChange = { onChange(setField(activeField, it)) },
            onValueChangeFinished = onChangeFinished,
            onReset = { onChange(setField(activeField, 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TuneField.entries.forEach { f ->
                val v = valueOf(f)
                SmallOptionPill(
                    text = if (abs(v) >= 0.5f) "${tr(f.label)} ${v.roundToInt()}" else tr(f.label),
                    selected = f == activeField,
                    activeDot = abs(v) >= 0.5f,
                    onClick = { onSelectField(f) },
                )
            }
        }
    }
}

@Composable
private fun SelectiveControlPanel(
    subMode: SelectiveSubMode,
    onSubModeChange: (SelectiveSubMode) -> Unit,
    points: List<SelectivePoint>,
    selectedPointId: Long?,
    onSelectPoint: (Long) -> Unit,
    onAddPointCenter: () -> Unit,
    onDeletePoint: (Long) -> Unit,
    onUpdatePoint: (SelectivePoint) -> Unit,
    regions: List<RegionGrade>,
    selectedRegionId: Long?,
    onDeleteRegion: (Long) -> Unit,
    onUpdateRegion: (RegionGrade) -> Unit,
    activeParam: LocalParam,
    onSelectParam: (LocalParam) -> Unit,
    showMaskOverlay: Boolean,
    onToggleMaskOverlay: () -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 顶行：划区模式 + 红膜选区预览开关
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                SelectiveSubMode.entries.forEach { m ->
                    SmallOptionPill(
                        text = tr(m.label),
                        selected = m == subMode,
                        onClick = { onSubModeChange(m) },
                    )
                }
            }
            SmallOptionPill(
                text = if (showMaskOverlay) tr("红膜开") else tr("看选区"),
                selected = showMaskOverlay,
                onClick = onToggleMaskOverlay,
            )
        }

        if (subMode == SelectiveSubMode.UPOINT) {
            val activePt = points.firstOrNull { it.id == selectedPointId }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallOptionPill(text = tr("+ 加控制点"), selected = false, onClick = onAddPointCenter)
                points.forEachIndexed { idx, pt ->
                    SmallOptionPill(
                        text = "P${idx + 1}",
                        selected = pt.id == selectedPointId,
                        onClick = { onSelectPoint(pt.id) },
                    )
                }
                if (activePt != null) {
                    SmallOptionPill(
                        text = tr("删除"),
                        selected = false,
                        onClick = { onDeletePoint(activePt.id) },
                    )
                }
            }

            if (activePt == null) {
                Text(
                    text = tr("轻点图片任意位置放置 Snapseed 控制点（按色彩自动贴边划区）"),
                    color = textSecondary,
                    fontSize = 12.sp,
                )
            } else {
                val upointParams = listOf(
                    LocalParam.BRIGHTNESS, LocalParam.CONTRAST, LocalParam.SATURATION,
                    LocalParam.WARMTH, LocalParam.STRUCTURE, LocalParam.RADIUS, LocalParam.TOLERANCE,
                )
                val curParam = if (activeParam in upointParams) activeParam else LocalParam.BRIGHTNESS
                val (valNow, range, defVal) = when (curParam) {
                    LocalParam.BRIGHTNESS -> Triple(activePt.brightness, -100f..100f, 0f)
                    LocalParam.CONTRAST -> Triple(activePt.contrast, -100f..100f, 0f)
                    LocalParam.SATURATION -> Triple(activePt.saturation, -100f..100f, 0f)
                    LocalParam.WARMTH -> Triple(activePt.warmth, -100f..100f, 0f)
                    LocalParam.STRUCTURE -> Triple(activePt.structure, -100f..100f, 0f)
                    LocalParam.RADIUS -> Triple(activePt.radius * 100f, 5f..85f, 28f)
                    else -> Triple(activePt.colorTolerance * 100f, 8f..100f, 35f)
                }
                LabeledSliderRow(
                    label = tr(curParam.label),
                    value = valNow,
                    range = range,
                    onValueChange = { v ->
                        val next = when (curParam) {
                            LocalParam.BRIGHTNESS -> activePt.copy(brightness = v)
                            LocalParam.CONTRAST -> activePt.copy(contrast = v)
                            LocalParam.SATURATION -> activePt.copy(saturation = v)
                            LocalParam.WARMTH -> activePt.copy(warmth = v)
                            LocalParam.STRUCTURE -> activePt.copy(structure = v)
                            LocalParam.RADIUS -> activePt.copy(radius = (v / 100f).coerceIn(0.05f, 0.85f))
                            else -> activePt.copy(colorTolerance = (v / 100f).coerceIn(0.08f, 1f))
                        }
                        onUpdatePoint(next)
                    },
                    onReset = {
                        val next = when (curParam) {
                            LocalParam.BRIGHTNESS -> activePt.copy(brightness = defVal)
                            LocalParam.CONTRAST -> activePt.copy(contrast = defVal)
                            LocalParam.SATURATION -> activePt.copy(saturation = defVal)
                            LocalParam.WARMTH -> activePt.copy(warmth = defVal)
                            LocalParam.STRUCTURE -> activePt.copy(structure = defVal)
                            LocalParam.RADIUS -> activePt.copy(radius = defVal / 100f)
                            else -> activePt.copy(colorTolerance = defVal / 100f)
                        }
                        onUpdatePoint(next)
                    },
                    textPrimary = textPrimary,
                    textSecondary = textSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    upointParams.forEach { p ->
                        SmallOptionPill(
                            text = tr(p.label),
                            selected = p == curParam,
                            onClick = { onSelectParam(p) },
                        )
                    }
                }
            }
        } else {
            val reg = regions.firstOrNull { it.id == selectedRegionId }
            if (reg == null) {
                Text(tr("在图片上拖动即可划定选区"), color = textSecondary, fontSize = 12.sp)
            } else {
                val regionParams = listOf(
                    LocalParam.BRIGHTNESS, LocalParam.CONTRAST, LocalParam.SATURATION,
                    LocalParam.WARMTH, LocalParam.STRUCTURE, LocalParam.BLUR, LocalParam.MOSAIC, LocalParam.RADIUS,
                )
                val curParam = if (activeParam in regionParams) activeParam else LocalParam.BRIGHTNESS
                val (valNow, range, defVal) = when (curParam) {
                    LocalParam.BRIGHTNESS -> Triple(reg.brightness, -100f..100f, 0f)
                    LocalParam.CONTRAST -> Triple(reg.contrast, -100f..100f, 0f)
                    LocalParam.SATURATION -> Triple(reg.saturation, -100f..100f, 0f)
                    LocalParam.WARMTH -> Triple(reg.warmth, -100f..100f, 0f)
                    LocalParam.STRUCTURE -> Triple(reg.structure, -100f..100f, 0f)
                    LocalParam.BLUR -> Triple(reg.blurRadius.toFloat(), 0f..18f, 0f)
                    LocalParam.MOSAIC -> Triple(reg.mosaicBlock.toFloat(), 0f..32f, 0f)
                    else -> Triple(
                        (if (reg.type == RegionMaskType.BRUSH) reg.brushSize else reg.rx) * 100f,
                        3f..80f,
                        if (reg.type == RegionMaskType.BRUSH) 6f else 30f,
                    )
                }
                LabeledSliderRow(
                    label = tr(curParam.label),
                    value = valNow,
                    range = range,
                    onValueChange = { v ->
                        val next = when (curParam) {
                            LocalParam.BRIGHTNESS -> reg.copy(brightness = v)
                            LocalParam.CONTRAST -> reg.copy(contrast = v)
                            LocalParam.SATURATION -> reg.copy(saturation = v)
                            LocalParam.WARMTH -> reg.copy(warmth = v)
                            LocalParam.STRUCTURE -> reg.copy(structure = v)
                            LocalParam.BLUR -> reg.copy(blurRadius = v.roundToInt())
                            LocalParam.MOSAIC -> reg.copy(mosaicBlock = v.roundToInt())
                            else -> if (reg.type == RegionMaskType.BRUSH) {
                                reg.copy(brushSize = (v / 100f).coerceIn(0.02f, 0.25f))
                            } else {
                                reg.copy(rx = (v / 100f).coerceIn(0.08f, 0.85f), ry = (v / 100f).coerceIn(0.08f, 0.85f))
                            }
                        }
                        onUpdateRegion(next)
                    },
                    onReset = {
                        val next = when (curParam) {
                            LocalParam.BRIGHTNESS -> reg.copy(brightness = defVal)
                            LocalParam.CONTRAST -> reg.copy(contrast = defVal)
                            LocalParam.SATURATION -> reg.copy(saturation = defVal)
                            LocalParam.WARMTH -> reg.copy(warmth = defVal)
                            LocalParam.STRUCTURE -> reg.copy(structure = defVal)
                            LocalParam.BLUR -> reg.copy(blurRadius = 0)
                            LocalParam.MOSAIC -> reg.copy(mosaicBlock = 0)
                            else -> reg.copy(rx = 0.3f, ry = 0.3f, brushSize = 0.06f)
                        }
                        onUpdateRegion(next)
                    },
                    textPrimary = textPrimary,
                    textSecondary = textSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SmallOptionPill(
                        text = if (reg.invert) tr("已反选") else tr("反选"),
                        selected = reg.invert,
                        onClick = { onUpdateRegion(reg.copy(invert = !reg.invert)) },
                    )
                    if (reg.type == RegionMaskType.BRUSH && reg.brushStrokes.isNotEmpty()) {
                        SmallOptionPill(
                            text = tr("清笔触"),
                            selected = false,
                            onClick = { onUpdateRegion(reg.copy(brushStrokes = emptyList())) },
                        )
                    }
                    regionParams.forEach { p ->
                        SmallOptionPill(
                            text = tr(p.label),
                            selected = p == curParam,
                            onClick = { onSelectParam(p) },
                        )
                    }
                    SmallOptionPill(
                        text = tr("删选区"),
                        selected = false,
                        onClick = { onDeleteRegion(reg.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HslControlPanel(
    hsl: Map<HslBand, HslBandValue>,
    activeBand: HslBand,
    onSelectBand: (HslBand) -> Unit,
    onUpdateBand: (HslBand, HslBandValue) -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    val cur = hsl[activeBand] ?: HslBandValue()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 8 色相选择条
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HslBand.entries.forEach { band ->
                val selected = band == activeBand
                val changed = !(hsl[band]?.isNeutral() ?: true)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.noRippleClickable { onSelectBand(band) },
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(Color(band.swatchArgb))
                            .border(
                                width = if (selected) 2.5.dp else if (changed) 1.5.dp else 0.dp,
                                color = if (selected) Color.White else Color.White.copy(alpha = 0.5f),
                                shape = CircleShape,
                            ),
                    )
                    Text(
                        text = tr(band.label),
                        color = if (selected) textPrimary else textSecondary,
                        fontSize = 10.sp,
                    )
                }
            }
        }
        LabeledSliderRow(
            label = tr("色相"),
            value = cur.hue,
            range = -100f..100f,
            onValueChange = { onUpdateBand(activeBand, cur.copy(hue = it)) },
            onReset = { onUpdateBand(activeBand, cur.copy(hue = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        LabeledSliderRow(
            label = tr("饱和度"),
            value = cur.saturation,
            range = -100f..100f,
            onValueChange = { onUpdateBand(activeBand, cur.copy(saturation = it)) },
            onReset = { onUpdateBand(activeBand, cur.copy(saturation = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        LabeledSliderRow(
            label = tr("明度"),
            value = cur.luminance,
            range = -100f..100f,
            onValueChange = { onUpdateBand(activeBand, cur.copy(luminance = it)) },
            onReset = { onUpdateBand(activeBand, cur.copy(luminance = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
    }
}

@Composable
private fun CurvesControlPanel(
    curves: CurvesParams,
    channel: CurveChannel,
    onSelectChannel: (CurveChannel) -> Unit,
    onChangeCurves: (CurvesParams) -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    val ys = curves.forChannel(channel)
    var activeIdx by remember { mutableIntStateOf(-1) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CurveChannel.entries.forEach { ch ->
                SmallOptionPill(
                    text = tr(ch.label),
                    selected = ch == channel,
                    onClick = { onSelectChannel(ch) },
                )
            }
            Spacer(Modifier.weight(1f))
            SmallOptionPill(
                text = tr("S对比"),
                selected = false,
                onClick = { onChangeCurves(curves.withChannel(channel, listOf(0f, 0.18f, 0.5f, 0.82f, 1f))) },
            )
            SmallOptionPill(
                text = tr("胶片"),
                selected = false,
                onClick = { onChangeCurves(curves.withChannel(channel, listOf(0.08f, 0.26f, 0.52f, 0.78f, 0.94f))) },
            )
            SmallOptionPill(
                text = tr("重置"),
                selected = false,
                onClick = { onChangeCurves(curves.withChannel(channel, CurvesParams.DEFAULT_Y)) },
            )
        }

        // 交互式 5 控制点样条曲线画板
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(126.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF141311))
                .border(0.5.dp, Color(0xFF33302B), RoundedCornerShape(10.dp))
                .pointerInput(curves, channel) {
                    detectDragGestures(
                        onDragStart = { pos ->
                            val nx = (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            activeIdx = CurvesParams.DEFAULT_X.indices.minByOrNull {
                                abs(CurvesParams.DEFAULT_X[it] - nx)
                            } ?: 2
                        },
                        onDrag = { change, _ ->
                            if (activeIdx in 0..4) {
                                val ny = (1f - change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val nextYs = curves.forChannel(channel).toMutableList()
                                nextYs[activeIdx] = ny
                                onChangeCurves(curves.withChannel(channel, nextYs))
                            }
                        },
                        onDragEnd = { activeIdx = -1 },
                    )
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize().padding(10.dp)) {
                val w = size.width
                val h = size.height
                // 4x4 网格与对角参考线
                for (k in 1..3) {
                    val x = w * k / 4f
                    val y = h * k / 4f
                    drawLine(Color(0xFF2A2824), Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                    drawLine(Color(0xFF2A2824), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }
                drawLine(Color(0xFF3F3C36), Offset(0f, h), Offset(w, 0f), strokeWidth = 1.5f)

                val lut = ImageGradeCore.buildMonotoneCurveLut(CurvesParams.DEFAULT_X, ys)
                val path = Path().apply {
                    for (x in 0..255 step 4) {
                        val px = x / 255f * w
                        val py = (1f - lut[x] / 255f) * h
                        if (x == 0) moveTo(px, py) else lineTo(px, py)
                    }
                    lineTo(w, (1f - lut[255] / 255f) * h)
                }
                drawPath(path, Color(channel.lineArgb), style = Stroke(width = 3f))

                CurvesParams.DEFAULT_X.forEachIndexed { idx, nx ->
                    val cx = nx * w
                    val cy = (1f - ys[idx]) * h
                    drawCircle(Color(channel.lineArgb), radius = 9f, center = Offset(cx, cy))
                    drawCircle(Color(0xFF141311), radius = 4f, center = Offset(cx, cy))
                }
            }
        }
        Text(
            text = tr("拖动 5 个影调节点（黑场 / 阴影 / 中间调 / 高光 / 白场）实时塑形"),
            color = textSecondary,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun DetailsVignettePanel(
    details: DetailsParams,
    vignette: VignetteParams,
    onChangeDetails: (DetailsParams) -> Unit,
    onChangeVignette: (VignetteParams) -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        LabeledSliderRow(
            label = tr("结构"),
            value = details.structure,
            range = -100f..100f,
            onValueChange = { onChangeDetails(details.copy(structure = it)) },
            onReset = { onChangeDetails(details.copy(structure = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        LabeledSliderRow(
            label = tr("锐化"),
            value = details.sharpen,
            range = 0f..100f,
            onValueChange = { onChangeDetails(details.copy(sharpen = it)) },
            onReset = { onChangeDetails(details.copy(sharpen = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        LabeledSliderRow(
            label = tr("外圈暗角"),
            value = vignette.outerBrightness,
            range = -100f..50f,
            onValueChange = { onChangeVignette(vignette.copy(outerBrightness = it)) },
            onReset = { onChangeVignette(vignette.copy(outerBrightness = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        LabeledSliderRow(
            label = tr("内圈提亮"),
            value = vignette.innerBrightness,
            range = -50f..100f,
            onValueChange = { onChangeVignette(vignette.copy(innerBrightness = it)) },
            onReset = { onChangeVignette(vignette.copy(innerBrightness = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
    }
}

@Composable
private fun FilterPresetPanel(
    preset: FilterPreset,
    strength: Float,
    onSelectPreset: (FilterPreset) -> Unit,
    onChangeStrength: (Float) -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (preset != FilterPreset.NONE) {
            LabeledSliderRow(
                label = tr("滤镜强度"),
                value = strength * 100f,
                range = 0f..100f,
                onValueChange = { onChangeStrength((it / 100f).coerceIn(0f, 1f)) },
                onReset = { onChangeStrength(1f) },
                textPrimary = textPrimary,
                textSecondary = textSecondary,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterPreset.entries.forEach { p ->
                SmallOptionPill(
                    text = tr(p.label),
                    selected = p == preset,
                    onClick = { onSelectPreset(p) },
                )
            }
        }
    }
}

@Composable
private fun CropTransformPanel(
    transform: TransformParams,
    onChange: (TransformParams) -> Unit,
    onResetAll: () -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    fun applyAspect(ratioW: Float, ratioH: Float) {
        val target = ratioW / ratioH
        val rect = if (target >= 1f) {
            val h = (1f / target).coerceIn(0.2f, 1f)
            val m = (1f - h) * 0.5f
            NormalizedRect(0f, m, 1f, 1f - m)
        } else {
            val w = target.coerceIn(0.2f, 1f)
            val m = (1f - w) * 0.5f
            NormalizedRect(m, 0f, 1f - m, 1f)
        }
        onChange(transform.copy(cropRect = rect))
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LabeledSliderRow(
            label = tr("旋转扶正"),
            value = transform.straightenDeg,
            range = -45f..45f,
            onValueChange = { onChange(transform.copy(straightenDeg = it)) },
            onReset = { onChange(transform.copy(straightenDeg = 0f)) },
            textPrimary = textPrimary,
            textSecondary = textSecondary,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SmallOptionPill(text = tr("旋转90°"), selected = false, onClick = {
                onChange(transform.copy(rotate90 = (transform.rotate90 + 90) % 360))
            })
            SmallOptionPill(text = tr("水平翻转"), selected = transform.flipH, onClick = {
                onChange(transform.copy(flipH = !transform.flipH))
            })
            SmallOptionPill(text = tr("垂直翻转"), selected = transform.flipV, onClick = {
                onChange(transform.copy(flipV = !transform.flipV))
            })
            SmallOptionPill(text = tr("原比例"), selected = transform.cropRect.isFull(), onClick = {
                onChange(transform.copy(cropRect = NormalizedRect()))
            })
            SmallOptionPill(text = "1:1", selected = false, onClick = { applyAspect(1f, 1f) })
            SmallOptionPill(text = "4:3", selected = false, onClick = { applyAspect(4f, 3f) })
            SmallOptionPill(text = "3:4", selected = false, onClick = { applyAspect(3f, 4f) })
            SmallOptionPill(text = "16:9", selected = false, onClick = { applyAspect(16f, 9f) })
            SmallOptionPill(text = tr("全部重置"), selected = false, onClick = onResetAll)
        }
    }
}

@Composable
private fun LabeledSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (() -> Unit)? = null,
    onReset: () -> Unit,
    textPrimary: Color,
    textSecondary: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            color = textPrimary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(56.dp),
        )
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Clay,
                activeTrackColor = Clay,
                inactiveTrackColor = Color(0xFF3A3732),
            ),
            modifier = Modifier.weight(1f).height(30.dp),
        )
        Text(
            text = value.roundToInt().toString(),
            color = textSecondary,
            fontSize = 12.sp,
            modifier = Modifier
                .width(34.dp)
                .clickable(onClick = onReset),
        )
    }
}

@Composable
private fun SmallOptionPill(
    text: String,
    selected: Boolean,
    activeDot: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) Clay.copy(alpha = 0.28f) else Color(0xFF282623))
            .border(
                width = if (selected) 1.dp else 0.dp,
                color = if (selected) Clay else Color.Transparent,
                shape = RoundedCornerShape(12.dp),
            )
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = text,
                color = if (selected) Clay else Color(0xFFE5E1D8),
                fontSize = 11.sp,
                maxLines = 1,
            )
            if (activeDot && !selected) {
                Box(modifier = Modifier.size(4.dp).clip(CircleShape).background(Clay))
            }
        }
    }
}
