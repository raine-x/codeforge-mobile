package com.hxy.codeforge.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hxy.codeforge.BuildConfig
import com.hxy.codeforge.core.AppUpdater
import com.hxy.codeforge.core.UpdateManifest
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf
import com.hxy.codeforge.ui.theme.Clay
import kotlinx.coroutines.launch

/**
 * 关于与更新页：聚合版本号、Gitee 更新检查（支持下载校验与唤起安装）以及诊断日志入口。
 */
@Composable
internal fun AboutUpdateSection(onOpenDiagnostics: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var foundManifest by remember { mutableStateOf<UpdateManifest?>(null) }

    SectionTitle(tr("版本与更新"))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "CodeForge v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = trf("构建号：{0} · 更新源：Gitee", BuildConfig.VERSION_CODE),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            SmallPill(
                label = if (checking) tr("检查中…") else tr("检查更新"),
                primary = true,
                onClick = {
                    if (checking || downloading) return@SmallPill
                    checking = true
                    statusText = tr("正在检查更新…")
                    isError = false
                    scope.launch {
                        val res = AppUpdater.check(
                            currentVersionCode = BuildConfig.VERSION_CODE,
                            currentVersionName = BuildConfig.VERSION_NAME,
                        )
                        checking = false
                        res.onSuccess { r ->
                            if (r.hasUpdate) {
                                foundManifest = r.manifest
                                statusText = trf("发现新版本 v{0}", r.manifest.versionName)
                                isError = false
                            } else {
                                foundManifest = null
                                statusText = tr("已是最新版本")
                                isError = false
                            }
                        }.onFailure { err ->
                            statusText = trf("检查失败：{0}", err.message ?: err.javaClass.simpleName)
                            isError = true
                        }
                    }
                },
            )
        }

        if (statusText != null) {
            Text(
                text = statusText.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error else Clay,
            )
        }

        val manifest = foundManifest
        if (manifest != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val sizeLabel = formatBytes(manifest.sizeBytes)
            val meta = buildString {
                append("v${manifest.versionName}")
                if (manifest.versionCode > 0) append(" (${manifest.versionCode})")
                if (sizeLabel.isNotEmpty()) append(" · $sizeLabel")
                if (manifest.sha256.isNotEmpty()) append(" · SHA-256 ${manifest.sha256.take(12)}…")
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (manifest.changelog.isNotEmpty()) {
                Text(
                    text = manifest.changelog,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (downloading) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = Clay,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallPill(
                    label = if (downloading) trf("下载中 {0}%", (progress * 100).toInt()) else tr("下载并安装"),
                    primary = true,
                    onClick = {
                        if (downloading) return@SmallPill
                        if (!AppUpdater.canRequestPackageInstalls(context)) {
                            statusText = tr("请先允许 CodeForge 安装未知应用，授权后重试")
                            isError = false
                            AppUpdater.openInstallPermissionSettings(context)
                            return@SmallPill
                        }
                        downloading = true
                        progress = 0f
                        isError = false
                        statusText = tr("正在下载安装包…")
                        scope.launch {
                            val dl = AppUpdater.downloadApk(context, manifest) { p -> progress = p }
                            downloading = false
                            dl.onSuccess { file ->
                                statusText = tr("校验通过，正在拉起系统安装器…")
                                runCatching { AppUpdater.installApk(context, file) }
                                    .onFailure {
                                        statusText = trf("拉起安装器失败：{0}", it.message ?: it.javaClass.simpleName)
                                        isError = true
                                    }
                            }.onFailure { err ->
                                statusText = trf("下载失败：{0}", err.message ?: err.javaClass.simpleName)
                                isError = true
                            }
                        }
                    },
                )
                SmallPill(
                    label = tr("浏览器打开"),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(manifest.downloadUrl))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                )
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    SectionTitle(tr("排查与日志"))
    SubPageEntry(
        title = tr("诊断"),
        count = tr("日志与导出"),
        onClick = onOpenDiagnostics,
    )
}

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
