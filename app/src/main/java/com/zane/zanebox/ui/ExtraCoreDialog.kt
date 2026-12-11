package com.zane.zanebox.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.zane.zanebox.core.ExtraCoreInstallState
import com.zane.zanebox.core.ExtraCoreNative
import com.zane.zanebox.core.ExtraCoreStatus
import com.zane.zanebox.core.MultiCorePlanner

@Composable
internal fun extraCoreStateBadge(kind: String, statuses: Map<String, ExtraCoreStatus>): String {
    if (kind.equals(MultiCorePlanner.CORE_SING_BOX, ignoreCase = true)) {
        return uiText("内置")
    }
    return when (statuses[kind.lowercase()]?.state) {
        ExtraCoreInstallState.INSTALLED -> uiText("已下载")
        ExtraCoreInstallState.DOWNLOADING -> uiText("下载中")
        else -> uiText("未下载")
    }
}

@Composable
internal fun ExtraCoreDownloadDialog(
    kind: String,
    status: ExtraCoreStatus?,
    proxyPort: Int?,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val name = ExtraCoreNative.displayName(kind)
    val downloading = status?.isDownloading == true
    val compressedSize = status?.compressedBytes?.takeIf { it > 0L } ?: 0L
    val soSize = status?.soBytes?.takeIf { it > 0L } ?: 0L
    val totalBytes = status?.totalBytes?.takeIf { it > 0L } ?: compressedSize
    val downloadedBytes = status?.downloadedBytes ?: 0L
    val errorText = status?.error.orEmpty()
    val errorArg = status?.errorArg.orEmpty()
    val translatedError = if (errorText.isBlank()) {
        ""
    } else if (errorArg.isNotBlank()) {
        uiText(errorText, errorArg)
    } else {
        uiText(errorText)
    }

    UiAlertDialog(
        onDismissRequest = { if (!downloading) onDismiss() },
        title = { Text(uiText("下载 %s 内核", name)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("extra_core_download_dialog"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (compressedSize > 0L && soSize > 0L) {
                    Text(
                        uiText("压缩包约 %s（解压后 %s），下载校验通过后自动切换生效。", bytes(compressedSize), bytes(soSize)),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    if (proxyPort != null) uiText("将通过当前代理（127.0.0.1:%s）下载", proxyPort)
                    else uiText("将直接连接下载"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (downloading) {
                    if (totalBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { status?.progress ?: 0f },
                            modifier = Modifier.fillMaxWidth().testTag("extra_core_download_progress"),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().testTag("extra_core_download_progress"))
                    }
                    Text(
                        uiText("正在下载并校验… %s / %s", bytes(downloadedBytes), bytes(totalBytes)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (translatedError.isNotBlank()) {
                    Text(
                        translatedError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            if (!downloading) {
                TextButton(
                    onClick = onStart,
                    modifier = Modifier.testTag("extra_core_download_confirm"),
                ) {
                    Text(uiText(if (errorText.isBlank()) "开始下载" else "重试"))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = if (downloading) onCancel else onDismiss,
                modifier = Modifier.testTag("extra_core_download_cancel"),
            ) {
                Text(uiText("取消"))
            }
        },
    )
}
