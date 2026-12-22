package com.music.bitchord.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.sharedui.resources.*
import com.music.bitchord.ui.components.MENU_FROST_ALPHA
import com.music.bitchord.ui.components.MenuFrostDark
import com.music.bitchord.ui.components.liveMenuFrost
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.utils.containSheetGestures
import dev.chrisbanes.haze.HazeState
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import kotlin.math.roundToInt

private val DrawerShape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
private val ControlShape = RoundedCornerShape(16.dp)
private val ScrimColor = Color.Black.copy(alpha = 0.5f)
private val DrawerMaxWidth = 640.dp
private const val StepMs = 100
private const val DismissDragFraction = 0.25f

/** A player drawer for shifting all synced lyrics against the playback clock. */
@Composable
internal fun LyricsOffsetSheet(
    hazeState: HazeState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val offsetMs by PlayerSettings.lyricsOffsetMs.collectAsStateWithLifecycle()
    val host = PlayerPlatform.host
    val micState by host.micCalibrationState.collectAsStateWithLifecycle()
    val requestMicAndEnable = host.rememberMicPermissionRequester {
        host.setMicLyricsAutoSync(true)
        host.triggerMicLyricsCalibration()
    }
    val requestMicAndMeasure = host.rememberMicPermissionRequester {
        host.triggerMicLyricsCalibration()
    }
    val haptics = rememberHaptics()
    var drag by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableIntStateOf(0) }
    val drawerOffset by animateFloatAsState(
        targetValue = drag,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "lyricsOffsetDrawerOffset",
    )
    val scrimAlpha = if (height > 0) {
        (1f - drawerOffset / height).coerceIn(0f, 1f)
    } else {
        1f
    }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val reduceDynamicBlur by PlayerSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val frost = LocalPlayerFrost.current
    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = Color(0xFF34C759),
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = Color.White.copy(alpha = 0.90f),
        uncheckedTrackColor = Color.White.copy(alpha = 0.22f),
        uncheckedBorderColor = Color.White.copy(alpha = 0.18f),
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .containSheetGestures()
            .background(ScrimColor.copy(alpha = ScrimColor.alpha * scrimAlpha))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(
            visible = shown,
            enter = slideInVertically(tween(260, easing = FastOutSlowInEasing)) { it },
            exit = slideOutVertically(tween(180)) { it },
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = DrawerMaxWidth)
                    .fillMaxWidth()
                    .heightIn(max = 680.dp)
                    .onSizeChanged { height = it.height }
                    .offset { IntOffset(0, drawerOffset.roundToInt()) }
                    .clip(DrawerShape)
                    .then(
                        when {
                            reduceDynamicBlur -> Modifier.background(MenuFrostDark)
                            frost != null -> with(frost) {
                                Modifier.frostPanel(DrawerShape, MenuFrostDark.copy(alpha = MENU_FROST_ALPHA))
                            }
                            else -> Modifier.liveMenuFrost(hazeState, MenuFrostDark)
                        },
                    )
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(top = 10.dp, bottom = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Drag handle (owns swipe-to-dismiss cleanly without fighting list scroll)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(height) {
                            detectVerticalDragGestures(
                                onDragEnd = {
                                    if (height > 0 && drag > height * DismissDragFraction) {
                                        onDismiss()
                                    } else {
                                        drag = 0f
                                    }
                                },
                                onDragCancel = { drag = 0f },
                            ) { _, delta -> drag = (drag + delta).coerceAtLeast(0f) }
                        }
                        .padding(bottom = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(width = 36.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.25f)),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(Res.string.lyrics_offset),
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = Color.White,
                        modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                    )
                    Text(
                        text = stringResource(Res.string.lyrics_offset_description),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.58f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, top = 3.dp, bottom = 14.dp),
                    )

                    // Unified live slider (synchronized with automatic BT mic calibration, manually editable anytime)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ControlShape)
                            .background(Color.White.copy(alpha = 0.05f))
                            .padding(horizontal = 12.dp, vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = formatOffset(offsetMs),
                            style = MaterialTheme.typography.headlineMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = Color.White,
                        )
                        val modeHint = when {
                            micState.measuring -> "マイクで遅延を測定中..."
                            micState.manualOverride && micState.enabled && micState.outputConnected ->
                                "手動調整中 (${formatOffsetMs(offsetMs)})"
                            micState.enabled && micState.outputConnected && offsetMs != 0 ->
                                "自動補正と同期中 (${formatOffsetMs(offsetMs)}) · 手動で微調整可"
                            offsetMs < 0 -> "歌詞を ${formatAbsSec(offsetMs)} 遅らせています"
                            offsetMs > 0 -> "歌詞を ${formatAbsSec(offsetMs)} 早めています"
                            else -> "基準タイミング (0 ms)"
                        }
                        Text(
                            text = modeHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (micState.enabled && micState.outputConnected && !micState.manualOverride && offsetMs != 0) {
                                Color(0xFF7CE8A0)
                            } else {
                                Color.White.copy(alpha = 0.62f)
                            },
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OffsetButton(
                                label = "−",
                                contentDescription = stringResource(Res.string.decrease_lyrics_offset),
                                enabled = offsetMs > MIN_LYRICS_OFFSET_MS,
                            ) {
                                haptics.play(Haptic.Select)
                                host.onManualLyricsOffsetChanged(
                                    (offsetMs - StepMs).coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS),
                                )
                            }
                            ThinSlider(
                                value = offsetToFraction(offsetMs),
                                onValueChange = { host.onManualLyricsOffsetChanged(fractionToOffset(it)) },
                                idleHeight = 6.dp,
                                activeHeight = 10.dp,
                                modifier = Modifier.weight(1f),
                            )
                            OffsetButton(
                                label = "+",
                                contentDescription = stringResource(Res.string.increase_lyrics_offset),
                                enabled = offsetMs < MAX_LYRICS_OFFSET_MS,
                            ) {
                                haptics.play(Haptic.Select)
                                host.onManualLyricsOffsetChanged(
                                    (offsetMs + StepMs).coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS),
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 42.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("−5.0s (遅らせる)", style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.42f))
                            Text("+5.0s (早める)", style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.42f))
                        }
                    }

                    Text(
                        text = stringResource(Res.string.lyrics_offset_reset),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White.copy(alpha = if (offsetMs == 0 && !micState.manualOverride) 0.35f else 0.85f),
                        modifier = Modifier
                            .padding(top = 10.dp)
                            .clip(CircleShape)
                            .clickable(enabled = offsetMs != 0 || micState.manualOverride) {
                                haptics.play(Haptic.Tap)
                                host.resetLyricsOffset()
                            }
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                    )

                    if (host.micCalibrationSupported) {
                        Spacer(Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(ControlShape)
                                .background(Color.White.copy(alpha = 0.06f))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (micState.carConnected) Icons.Rounded.DirectionsCar else Icons.Rounded.BluetoothAudio,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.9f),
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "Bluetooth / Android Auto 遅延の自動補正 (マイク)",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                    )
                                    Text(
                                        text = "再生画面のまま自動計測しメーターへ同期（Android Auto 接続時は自動でON・0〜5000ms対応）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.58f),
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Switch(
                                    checked = micState.enabled,
                                    onCheckedChange = { checked ->
                                        haptics.play(Haptic.Select)
                                        if (checked) {
                                            if (micState.hasPermission) {
                                                host.setMicLyricsAutoSync(true)
                                                host.triggerMicLyricsCalibration()
                                            } else {
                                                requestMicAndEnable()
                                            }
                                        } else {
                                            host.setMicLyricsAutoSync(false)
                                        }
                                    },
                                    colors = switchColors,
                                )
                            }

                            Spacer(Modifier.height(8.dp))

                            val deviceLabel = when {
                                micState.carConnected -> "接続中: Android Auto"
                                micState.bluetoothConnected && !micState.deviceName.isNullOrBlank() ->
                                    "接続中: ${micState.deviceName}"
                                micState.bluetoothConnected -> "Bluetooth 出力中"
                                else -> "Bluetooth / Android Auto 未接続"
                            }
                            Text(
                                text = "$deviceLabel · 適用中 ${formatOffsetMs(offsetMs)}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (offsetMs != 0 && micState.outputConnected) Color(0xFF7CE8A0) else Color.White.copy(alpha = 0.80f),
                            )
                            if (micState.statusText.isNotBlank()) {
                                Text(
                                    text = micState.statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.55f),
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }

                            Spacer(Modifier.height(10.dp))

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(alpha = if (micState.measuring) 0.10f else 0.16f))
                                    .clickable(enabled = !micState.measuring) {
                                        haptics.play(Haptic.Tap)
                                        if (micState.hasPermission) {
                                            host.triggerMicLyricsCalibration()
                                        } else {
                                            requestMicAndMeasure()
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (micState.measuring) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp,
                                        color = Color.White,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.Mic,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = if (micState.measuring) "マイクで測定中..." else "今すぐマイクで測定",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = Color.White,
                                )
                            }

                            // Per-device Bluetooth auto-sync list
                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(thickness = 0.5.dp, color = Color.White.copy(alpha = 0.12f))
                            Spacer(Modifier.height(10.dp))

                            Text(
                                text = "機器ごとの自動補正 ON / OFF",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White.copy(alpha = 0.85f),
                            )
                            Text(
                                text = "カーナビはON・イヤホンはOFFのように接続機器ごとに切り替えられます",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.50f),
                                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                            )

                            if (micState.knownDevices.isEmpty()) {
                                Text(
                                    text = "Bluetooth 機器や Android Auto を接続すると自動でリストに追加されます",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.45f),
                                    modifier = Modifier.padding(vertical = 6.dp),
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    micState.knownDevices.forEach { dev ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(
                                                    if (dev.connectedNow) {
                                                        Color(0xFF34C759).copy(alpha = 0.14f)
                                                    } else {
                                                        Color.White.copy(alpha = 0.05f)
                                                    },
                                                )
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                imageVector = when {
                                                    dev.name == "Android Auto" -> Icons.Rounded.DirectionsCar
                                                    dev.connectedNow -> Icons.Rounded.BluetoothAudio
                                                    else -> Icons.Rounded.Bluetooth
                                                },
                                                contentDescription = null,
                                                tint = if (dev.connectedNow) Color(0xFF7CE8A0) else Color.White.copy(alpha = 0.65f),
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    text = dev.name,
                                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                                    color = Color.White,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (dev.connectedNow) {
                                                    Text(
                                                        text = "接続中",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = Color(0xFF7CE8A0),
                                                    )
                                                }
                                            }
                                            if (!dev.connectedNow) {
                                                IconButton(
                                                    onClick = {
                                                        haptics.play(Haptic.Tap)
                                                        host.removeKnownBluetoothDevice(dev.name)
                                                    },
                                                    modifier = Modifier.size(28.dp),
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Close,
                                                        contentDescription = null,
                                                        tint = Color.White.copy(alpha = 0.45f),
                                                        modifier = Modifier.size(15.dp),
                                                    )
                                                }
                                                Spacer(Modifier.width(2.dp))
                                            }
                                            Switch(
                                                checked = dev.autoSyncEnabled,
                                                onCheckedChange = { checked ->
                                                    haptics.play(Haptic.Select)
                                                    host.setMicLyricsDeviceEnabled(dev.name, checked)
                                                },
                                                colors = switchColors,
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
}

@Composable
private fun OffsetButton(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.semantics { this.contentDescription = contentDescription },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleLarge,
            color = Color.White.copy(alpha = if (enabled) 0.85f else 0.25f),
        )
    }
}

private fun offsetToFraction(offsetMs: Int): Float =
    (offsetMs - MIN_LYRICS_OFFSET_MS).toFloat() /
        (MAX_LYRICS_OFFSET_MS - MIN_LYRICS_OFFSET_MS)

private fun fractionToOffset(fraction: Float): Int {
    val raw = MIN_LYRICS_OFFSET_MS +
        fraction.coerceIn(0f, 1f) *
        (MAX_LYRICS_OFFSET_MS - MIN_LYRICS_OFFSET_MS)
    return (raw / StepMs).roundToInt() * StepMs
}

private fun formatOffset(offsetMs: Int): String = when {
    offsetMs == 0 -> "0.0 s"
    else -> String.format(Locale.getDefault(), "%+.1f s", offsetMs / 1_000f)
}

private fun formatAbsSec(offsetMs: Int): String = String.format(
    Locale.getDefault(),
    "%.1f 秒",
    kotlin.math.abs(offsetMs) / 1_000f,
)

private fun formatOffsetMs(offsetMs: Int): String = when {
    offsetMs > 0 -> "+$offsetMs ms"
    else -> "$offsetMs ms"
}
