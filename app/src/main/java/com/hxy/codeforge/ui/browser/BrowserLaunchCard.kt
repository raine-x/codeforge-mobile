package com.hxy.codeforge.ui.browser

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hxy.codeforge.ui.chat.LocalAttachmentRoot
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.theme.Clay

/**
 * ```browser 围栏的渲染：AI 用它把地址或本地网页交给内置浏览器（暴露「拉起浏览器」的能力）。
 *
 * 横屏（右栏可用）且回答已生成完成时，自动在右栏打开一次；竖屏只显示卡片，避免整屏遮住对话。
 * 地址解析与「打开」按钮和右栏地址栏共用 [parseBrowserAddress] + [BrowserController.open]。
 */
@Composable
fun BrowserLaunchCard(
    url: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
) {
    val controller = LocalBrowserController.current
    val workspaceRoot = LocalAttachmentRoot.current
    val context = LocalContext.current
    val target = remember(url, workspaceRoot) { parseBrowserAddress(url, workspaceRoot) }
    // 只有本次生成过程中经历过流式的卡片才自动拉起：历史消息里的旧围栏只显示卡片，不擅自开栏
    var seenStreaming by remember(url) { mutableStateOf(streaming) }
    LaunchedEffect(streaming) { if (streaming) seenStreaming = true }

    // 同一地址只自动打开一次：列表滚动/重建不会反复弹标签页，手动点「打开」不受限
    LaunchedEffect(url, streaming, controller?.rightPaneAvailable, seenStreaming) {
        val c = controller ?: return@LaunchedEffect
        if (!streaming && seenStreaming && target != null && c.rightPaneAvailable && c.claimAutoOpen(url)) {
            c.open(target)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = tr("浏览器"),
            style = MaterialTheme.typography.labelMedium,
            color = Clay,
        )
        Text(
            text = url.trim(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LaunchChip(tr("打开")) { target?.let { controller?.open(it) } }
            if (url.trim().startsWith("http", ignoreCase = true)) {
                LaunchChip(tr("系统浏览器")) {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LaunchChip(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surface)
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}
