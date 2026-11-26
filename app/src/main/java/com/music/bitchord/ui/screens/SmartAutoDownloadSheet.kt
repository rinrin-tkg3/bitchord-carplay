package com.music.bitchord.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AutoDownloadQuality
import com.music.bitchord.data.settings.AutoDownloadTarget
import com.music.bitchord.download.AutoDownloadManager
import com.music.bitchord.download.AutoDownloadManager.SmartDownloadRunState
import com.music.bitchord.ui.components.IosSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartAutoDownloadSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val target by AppSettings.autoDownloadTarget.collectAsStateWithLifecycle()
    val quality by AppSettings.autoDownloadQuality.collectAsStateWithLifecycle()
    val maxSongs by AppSettings.autoDownloadMaxSongs.collectAsStateWithLifecycle()
    val maxStorageMb by AppSettings.autoDownloadMaxStorageMb.collectAsStateWithLifecycle()
    val metered by AppSettings.meteredConnection.collectAsStateWithLifecycle()

    val aiEnabled by AppSettings.aiMatchVerifierEnabled.collectAsStateWithLifecycle()
    val aiProvider by AppSettings.aiMatchProvider.collectAsStateWithLifecycle()
    val aiApiKey by AppSettings.aiMatchApiKey.collectAsStateWithLifecycle()
    val aiBaseUrl by AppSettings.aiMatchBaseUrl.collectAsStateWithLifecycle()
    val aiModel by AppSettings.aiMatchModel.collectAsStateWithLifecycle()

    val autoDownloadedIds by AutoDownloadManager.autoDownloadedIds.collectAsStateWithLifecycle()
    val runState by AutoDownloadManager.runState.collectAsStateWithLifecycle()

    // Compute disk size and real-time Wi-Fi guard off the main thread so opening the sheet is instant
    var totalBytes by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(autoDownloadedIds) {
        totalBytes = withContext(Dispatchers.IO) {
            AutoDownloadManager.totalAutoDownloadedBytes(context)
        }
    }
    val totalMb = totalBytes?.div(1024L * 1024L)

    var wifiCheckTick by remember { mutableIntStateOf(0) }
    var wifiGuard by remember {
        mutableStateOf(
            if (metered == false) {
                AutoDownloadManager.WifiGuardResult(
                    allowed = true,
                    title = "Wi-Fi接続中（確認中...）",
                    reason = "定額Wi-Fiネットワークを確認しています...",
                )
            } else {
                AutoDownloadManager.WifiGuardResult(
                    allowed = false,
                    title = "通信環境を確認中...",
                    reason = "Wi-Fi接続状態を確認しています...",
                )
            },
        )
    }
    LaunchedEffect(metered, wifiCheckTick) {
        wifiGuard = withContext(Dispatchers.IO) {
            AutoDownloadManager.checkWifiGuard(context)
        }
    }

    var wifiWarningDialog by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showApiKey by remember { mutableStateOf(false) }
    var showAdvancedLlmConfig by remember {
        mutableStateOf(
            !AppSettings.hasBuiltInGeminiKey ||
                aiApiKey.isNotBlank() ||
                aiProvider != SmartMatchVerifier.Provider.GEMINI,
        )
    }
    var testingLlm by remember { mutableStateOf(false) }
    var llmTestResult by remember { mutableStateOf<String?>(null) }

    // Surface mid-download Wi-Fi drop alert if connection dropped while running
    LaunchedEffect(runState) {
        when (val st = runState) {
            is SmartDownloadRunState.AbortedNotWifi -> {
                wifiWarningDialog = "Wi-Fi接続が切れたため停止しました" to st.reason
            }
            else -> Unit
        }
    }

    val isRunning = runState is SmartDownloadRunState.Collecting || runState is SmartDownloadRunState.Downloading

    if (wifiWarningDialog != null) {
        val (warnTitle, warnReason) = wifiWarningDialog!!
        AlertDialog(
            onDismissRequest = {
                wifiWarningDialog = null
                AutoDownloadManager.resetRunState()
            },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.WifiOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(30.dp),
                )
            },
            title = {
                Text(
                    text = warnTitle,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                )
            },
            text = {
                Text(
                    text = warnReason,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        wifiWarningDialog = null
                        wifiCheckTick++
                        AutoDownloadManager.resetRunState()
                    },
                ) {
                    Text("閉じる")
                }
            },
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = null,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 32.dp),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "スマートダウンロード",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "手動実行・Wi-Fi限定で安全にまとめて保存",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "閉じる",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
            )

            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Live Wi-Fi Guard Status Banner + Manual Execute Control
                item {
                    val safeColor = Color(0xFF2E7D32)
                    val warnColor = MaterialTheme.colorScheme.error
                    val bannerTint = if (wifiGuard.allowed) safeColor else warnColor

                    SheetCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            // Live Wi-Fi indicator row
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = bannerTint.copy(alpha = 0.12f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = if (wifiGuard.allowed) Icons.Rounded.Wifi else Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = bannerTint,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = wifiGuard.title,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = bannerTint,
                                        )
                                        Text(
                                            text = wifiGuard.reason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = { wifiCheckTick++ },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.Refresh,
                                            contentDescription = "通信状態を再確認",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }

                            // Saved count summary
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Rounded.Bolt,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "保存済み楽曲",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                Text(
                                    text = if (totalMb != null) {
                                        "${autoDownloadedIds.size} 曲 (約 $totalMb MB)"
                                    } else {
                                        "${autoDownloadedIds.size} 曲 (容量計算中...)"
                                    },
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }

                            // Live run status / progress
                            when (val st = runState) {
                                is SmartDownloadRunState.Collecting -> {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = st.stage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                }
                                is SmartDownloadRunState.Downloading -> {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = "ダウンロードキューに追加中 (${st.queued}/${st.total}): ${st.currentTitle}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 2,
                                        )
                                        LinearProgressIndicator(
                                            progress = { (st.queued.toFloat() / st.total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                is SmartDownloadRunState.Completed -> {
                                    val msg = buildString {
                                        if (st.queued > 0) append("${st.queued}曲をダウンロードキューに追加しました")
                                        else append("対象曲はすべて保存済みです")
                                        if (st.alreadySaved > 0) append("（既存 ${st.alreadySaved}曲）")
                                        if (st.skippedByLimit > 0) append("・容量上限で ${st.skippedByLimit}曲スキップ")
                                    }
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = safeColor,
                                    )
                                }
                                is SmartDownloadRunState.AbortedNotWifi -> {
                                    Text(
                                        text = "Wi-Fi切断を検知したためダウンロードを停止しました",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = warnColor,
                                    )
                                }
                                is SmartDownloadRunState.Cancelled -> {
                                    Text(
                                        text = "スマートダウンロードを停止しました",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                is SmartDownloadRunState.Error -> {
                                    Text(
                                        text = "エラー: ${st.message}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = warnColor,
                                    )
                                }
                                else -> Unit
                            }

                            // Primary Manual Execute / Stop button
                            if (isRunning) {
                                Button(
                                    onClick = { AutoDownloadManager.cancelManualSync() },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError,
                                    ),
                                ) {
                                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("スマートダウンロードを停止")
                                }
                            } else {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                AutoDownloadManager.startManualSync(context)
                                            }
                                            wifiGuard = res
                                            if (!res.allowed) {
                                                wifiWarningDialog = res.title to res.reason
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("スマートダウンロードを実行")
                                }
                            }

                            Text(
                                text = "※ 自動でのバックグラウンド実行は廃止されました。ボタンを押した時のみ、Wi-Fi接続を確認してから実行します（途中でWi-Fiが切れた場合も即座に停止します）。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            if (autoDownloadedIds.isNotEmpty() && !isRunning) {
                                OutlinedButton(
                                    onClick = {
                                        AutoDownloadManager.clearAutoDownloads(context)
                                        Toast.makeText(context, "スマートダウンロードした曲をすべて削除しました", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error,
                                    ),
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("保存済みのスマートDL曲を一括削除")
                                }
                            }
                        }
                    }
                }

                // Target Selection Card
                item {
                    SheetSectionHeader(title = "ダウンロード対象")
                    SheetCard {
                        AutoDownloadTarget.entries.forEachIndexed { index, itemTarget ->
                            if (index > 0) SheetDivider()
                            OptionRow(
                                title = itemTarget.label,
                                subtitle = when (itemTarget) {
                                    AutoDownloadTarget.BOTH -> "高く評価した曲とよく聴く曲の両方を対象にします"
                                    AutoDownloadTarget.LIKED_ONLY -> "高く評価した楽曲のみを対象にします"
                                    AutoDownloadTarget.TOP_PLAYED_ONLY -> "再生回数が多い上位曲のみを対象にします"
                                },
                                selected = target == itemTarget,
                                onClick = { AppSettings.setAutoDownloadTarget(itemTarget) },
                            )
                        }
                    }
                }

                // Audio Quality Card
                item {
                    SheetSectionHeader(title = "ダウンロード音質")
                    SheetCard {
                        AutoDownloadQuality.entries.forEachIndexed { index, itemQuality ->
                            if (index > 0) SheetDivider()
                            OptionRow(
                                title = itemQuality.label,
                                subtitle = itemQuality.detail,
                                selected = quality == itemQuality,
                                onClick = { AppSettings.setAutoDownloadQuality(itemQuality) },
                            )
                        }
                        SheetDivider()
                        Text(
                            text = "※ 無理にAACを探さず原曲の最高音質（Opus/FLAC等）をそのまま保存し、iPhone/CarPlay連携時のみアプリ内蔵コンバーターで256kbps M4Aへ自動変換します。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }

                // Max Songs Limit Card
                item {
                    SheetSectionHeader(title = "最大曲数制限")
                    SheetCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (maxSongs == 0) "無制限" else "$maxSongs 曲",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                val approxEst = if (maxSongs == 0) {
                                    "空き容量次第"
                                } else if (maxSongs >= 1000) {
                                    "約${String.format(java.util.Locale.US, "%.1f", maxSongs * 8.0 / 1024)} GB"
                                } else {
                                    "約${(maxSongs * 8.0).toInt()} MB"
                                }
                                Text(
                                    text = "目安: $approxEst",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            Spacer(Modifier.height(12.dp))

                            var sliderPos by remember(maxSongs) {
                                mutableFloatStateOf(if (maxSongs <= 0) 2000f else maxSongs.toFloat().coerceIn(20f, 2000f))
                            }
                            Slider(
                                value = sliderPos,
                                onValueChange = {
                                    sliderPos = it
                                    val rounded = ((it / 10f).roundToInt() * 10).coerceIn(20, 2000)
                                    AppSettings.setAutoDownloadMaxSongs(rounded)
                                },
                                valueRange = 20f..2000f,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Spacer(Modifier.height(12.dp))

                            Text(
                                text = "クイック選択",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val presets = listOf(30, 50, 100, 200, 300, 500, 1000, 2000, 0)
                                presets.forEach { count ->
                                    val isSelected = maxSongs == count
                                    val label = if (count == 0) "無制限" else "$count 曲"
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.clickable {
                                            AppSettings.setAutoDownloadMaxSongs(count)
                                        },
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Max Storage Limit Card (compact chips for snappy sheet rendering)
                item(key = "storage_limit") {
                    SheetSectionHeader(title = "最大ストレージ容量制限")
                    SheetCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val storageOptions = remember {
                                listOf(
                                    500 to "500 MB",
                                    1000 to "1 GB",
                                    2000 to "2 GB",
                                    5000 to "5 GB",
                                    10000 to "10 GB",
                                    20000 to "20 GB",
                                    50000 to "50 GB",
                                    0 to "無制限",
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = storageOptions.firstOrNull { it.first == maxStorageMb }?.second
                                        ?: if (maxStorageMb == 0) "無制限" else "$maxStorageMb MB",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = if (maxStorageMb == 0) "空き容量がある限り保存" else "上限超過時は優先度の低い曲を整理",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                storageOptions.forEach { (mb, label) ->
                                    val isSelected = maxStorageMb == mb
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.clickable {
                                            AppSettings.setAutoDownloadMaxStorageMb(mb)
                                        },
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Built-in / Custom AI (LLM) Track & Lyrics Semantic Verifier Card
                item {
                    SheetSectionHeader(title = "AI (LLM) 楽曲バージョン・歌詞照合")
                    SheetCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.Psychology,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "LLM照合を有効化",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "(〇〇MIX)・(ソロバージョン)・ショート版と原曲の取り違えや、全プロバイダーの歌詞誤一致をLLMで精密判定します",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                IosSwitch(
                                    checked = aiEnabled,
                                    onCheckedChange = AppSettings::setAiMatchVerifierEnabled,
                                )
                            }

                            if (aiEnabled) {
                                val usingBuiltInGemini = AppSettings.hasBuiltInGeminiKey &&
                                    aiProvider == SmartMatchVerifier.Provider.GEMINI &&
                                    aiApiKey.isBlank()

                                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

                                if (usingBuiltInGemini) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = Color(0xFF2E7D32).copy(alpha = 0.14f),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = Color(0xFF4CAF50),
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    text = "内蔵 Gemini AI 設定済み（自動有効）",
                                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                                    color = Color(0xFF4CAF50),
                                                )
                                                Text(
                                                    text = "モデル: ${aiModel.ifBlank { aiProvider.defaultModel }}（ローカルキャッシュ対応・追加設定不要）",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }

                                OutlinedButton(
                                    enabled = !testingLlm,
                                    onClick = {
                                        testingLlm = true
                                        llmTestResult = null
                                        scope.launch {
                                            val result = SmartMatchVerifier.testConnection()
                                            testingLlm = false
                                            llmTestResult = result.fold(
                                                onSuccess = { "✓ $it" },
                                                onFailure = { "✗ ${it.message ?: "接続に失敗しました"}" },
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    if (testingLlm) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("接続テスト中...")
                                    } else {
                                        Text("LLM 接続テスト")
                                    }
                                }

                                llmTestResult?.let { msg ->
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (msg.startsWith("✓")) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error,
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { showAdvancedLlmConfig = !showAdvancedLlmConfig }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "カスタムAPIキー・詳細設定",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Icon(
                                        imageVector = if (showAdvancedLlmConfig) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }

                                if (showAdvancedLlmConfig) {
                                    Text(
                                        text = "プロバイダー",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        SmartMatchVerifier.Provider.entries.forEach { prov ->
                                            val selected = aiProvider == prov
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                                contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .clickable {
                                                        AppSettings.setAiMatchProvider(prov)
                                                        llmTestResult = null
                                                    },
                                            ) {
                                                Text(
                                                    text = if (prov == SmartMatchVerifier.Provider.GEMINI) "Gemini API" else "OpenAI互換",
                                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                )
                                            }
                                        }
                                    }

                                    OutlinedTextField(
                                        value = aiApiKey,
                                        onValueChange = {
                                            AppSettings.setAiMatchApiKey(it)
                                            llmTestResult = null
                                        },
                                        label = { Text("APIキー（任意の上書き）") },
                                        placeholder = {
                                            Text(
                                                when {
                                                    aiProvider == SmartMatchVerifier.Provider.GEMINI && AppSettings.hasBuiltInGeminiKey ->
                                                        "空欄時は内蔵 Gemini キーを自動使用"
                                                    aiProvider == SmartMatchVerifier.Provider.GEMINI ->
                                                        "AIza..."
                                                    else ->
                                                        "sk-... (ローカルLLMは空欄可)"
                                                },
                                            )
                                        },
                                        singleLine = true,
                                        visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                                        trailingIcon = {
                                            IconButton(onClick = { showApiKey = !showApiKey }) {
                                                Icon(
                                                    if (showApiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                                    contentDescription = null,
                                                )
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )

                                    OutlinedTextField(
                                        value = aiModel,
                                        onValueChange = {
                                            AppSettings.setAiMatchModel(it)
                                            llmTestResult = null
                                        },
                                        label = { Text("モデル名") },
                                        placeholder = { Text(aiProvider.defaultModel) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )

                                    if (aiProvider == SmartMatchVerifier.Provider.OPENAI_COMPATIBLE) {
                                        OutlinedTextField(
                                            value = aiBaseUrl,
                                            onValueChange = {
                                                AppSettings.setAiMatchBaseUrl(it)
                                                llmTestResult = null
                                            },
                                            label = { Text("エンドポイント Base URL") },
                                            placeholder = { Text(aiProvider.defaultBaseUrl) },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
    )
}

@Composable
private fun SheetCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column { content() }
    }
}

@Composable
private fun SheetDivider() {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        modifier = Modifier.padding(start = 16.dp),
    )
}

@Composable
private fun OptionRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selected) {
            Spacer(Modifier.width(12.dp))
            Icon(
                Icons.Rounded.Check,
                contentDescription = "選択中",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
