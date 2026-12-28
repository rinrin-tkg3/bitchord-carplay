package com.music.bitchord.ui.components

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.DownloadedLyricsRefresher
import com.music.bitchord.download.Downloads
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.materials.ExperimentalHazeMaterialsApi
import dev.chrisbanes.haze.materials.HazeMaterials

/**
 * Root-level overlay dialog for refreshing lyrics of already-downloaded tracks
 * without re-downloading audio. Hosted alongside [LyricsSourcesDialog] in
 * `MainActivity` so it always opens cleanly above every Settings screen.
 */
@OptIn(ExperimentalHazeMaterialsApi::class)
@Composable
fun BulkLyricsRefreshDialog(
    hazeState: HazeState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val reduceDynamicBlur by AppSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val progress by DownloadedLyricsRefresher.progress.collectAsStateWithLifecycle()
    val savedOrder by AppSettings.lyricsSourceOrder.collectAsStateWithLifecycle()
    val enabledSources by AppSettings.lyricsSources.collectAsStateWithLifecycle()
    val prioritizeSyllable by AppSettings.prioritizeSyllableSync.collectAsStateWithLifecycle()
    val savedMetadata by Downloads.savedMetadata.collectAsStateWithLifecycle()
    val savedMap by Downloads.saved.collectAsStateWithLifecycle()

    val orderedEnabled = remember(savedOrder, enabledSources) {
        LyricsSource.ordered(savedOrder).filter { it in enabledSources }
    }
    val priorityPreview = remember(orderedEnabled) {
        orderedEnabled.take(4).joinToString(" → ") { it.label } +
            if (orderedEnabled.size > 4) " …" else ""
    }
    val uniqueTrackCount = remember(savedMetadata, savedMap) {
        val metaUris = savedMetadata.values.mapTo(HashSet()) { it.uri }
        if (metaUris.isNotEmpty()) metaUris.size else savedMap.values.toSet().size
    }
    val notifyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* 拒否された場合でもバックグラウンドの同期サービス自体は継続します */ }

    fun launchWithNotificationPermission(mode: DownloadedLyricsRefresher.Mode, toastText: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifyPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        DownloadedLyricsRefresher.start(context, mode)
        Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
    }

    val shape = RoundedCornerShape(22.dp)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SCRIM_COLOR)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss,
            )
            .padding(horizontal = 20.dp, vertical = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 280.dp, max = 360.dp)
                .fillMaxWidth()
                .clip(shape)
                .then(
                    if (reduceDynamicBlur) {
                        Modifier.background(MaterialTheme.colorScheme.surface)
                    } else {
                        Modifier.optimizedHazeEffect(
                            state = hazeState,
                            style = HazeMaterials.regular(MaterialTheme.colorScheme.surface),
                        )
                    },
                )
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                )
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "ダウンロード済み曲の歌詞を一括再取得",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "音声ファイルはそのまま残し、保存済みの歌詞だけを現在の優先順位順で再取得・差し替えします。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "現在の優先順位: ${priorityPreview.ifEmpty { "なし" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "文字同期を優先: ${if (prioritizeSyllable) "ON（文字同期があれば優先）" else "OFF（優先順位を厳密に優先）"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "対象ダウンロード曲数: ${uniqueTrackCount}曲",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (progress.running) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (progress.total <= 0) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp),
                            )
                            Text(
                                text = progress.currentTitle.ifBlank { "ダウンロード済み曲を確認中..." },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { progress.fraction.coerceAtLeast(0.02f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp),
                            )
                            Text(
                                text = "${progress.processed} / ${progress.total} 曲処理済み（更新: ${progress.updated} / そのまま: ${progress.skipped} / 未取得: ${progress.failed}）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (progress.currentTitle.isNotBlank()) {
                                Text(
                                    text = "処理中: ${progress.currentTitle}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                } else {
                    if (!progress.finishedSummary.isNullOrBlank()) {
                        Text(
                            text = progress.finishedSummary!!,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = {
                                launchWithNotificationPermission(
                                    DownloadedLyricsRefresher.Mode.UPGRADE_TO_PRIORITY,
                                    "優先順位に合わせて歌詞の再取得を開始しました（通知で進捗を確認できます）",
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("優先順位に合わせて最適化（おすすめ）")
                        }
                        Text(
                            text = "より優先順位が高い媒体や同期歌詞に改善できる曲だけを再取得します。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = {
                                launchWithNotificationPermission(
                                    DownloadedLyricsRefresher.Mode.ALL,
                                    "全ダウンロード曲の歌詞再取得を開始しました（通知で進捗を確認できます）",
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("すべてのダウンロード曲の歌詞を再取得")
                        }
                        Text(
                            text = "全ダウンロード曲の歌詞を強制的に再取得します（同期歌詞を非同期で上書きすることはありません）。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (progress.running) {
                    TextButton(onClick = onDismiss) {
                        Text("バックグラウンドで続行")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { DownloadedLyricsRefresher.cancel() }) {
                        Text("中止", color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    TextButton(onClick = onDismiss) {
                        Text("閉じる")
                    }
                }
            }
        }
    }
}
