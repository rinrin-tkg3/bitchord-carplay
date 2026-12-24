package com.music.bitchord.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.settings.AppUiStyle
import com.music.bitchord.data.settings.GlassHqMaterial
import com.music.bitchord.data.settings.GlassHqTint
import com.music.bitchord.data.settings.MaterialGlassPalette
import com.music.bitchord.ui.components.LocalMaterialGlassArtworkSeed
import com.music.bitchord.ui.components.materialGlassColorsFor
import com.music.bitchord.ui.icons.SfIcons

@Composable
internal fun UiStylePickerDialog(
    selected: AppUiStyle,
    glassSupported: Boolean,
    onSelect: (AppUiStyle) -> Unit,
    onDismiss: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("UIデザイン・ガラススタイル") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppUiStyle.entries.forEach { style ->
                    val enabled = style == AppUiStyle.CLASSIC_FROST || glassSupported
                    val isSelected = style == selected
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (enabled) 1f else 0.45f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (isSelected) accent.copy(alpha = 0.14f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            )
                            .border(
                                width = if (isSelected) 1.5.dp else 0.5.dp,
                                color = if (isSelected) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clickable(enabled = enabled) { onSelect(style) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = style.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = if (!enabled) "Android 12 以上が必要です" else style.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = SfIcons.Check,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        UiStyleMiniPreview(style)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("閉じる")
            }
        },
    )
}

@Composable
private fun UiStyleMiniPreview(style: AppUiStyle) {
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() <= 0.5f || isSystemInDarkTheme()
    val backdrop = when (style) {
        AppUiStyle.CLASSIC_FROST -> Brush.horizontalGradient(
            listOf(Color(0xFF1F222A), Color(0xFF2D313C)),
        )
        AppUiStyle.CLASSIC_LIQUID_GLASS -> Brush.horizontalGradient(
            listOf(Color(0xFF282C3E), Color(0xFF1F384A), Color(0xFF39273D)),
        )
        AppUiStyle.GLASS_HQ -> Brush.horizontalGradient(
            listOf(Color(0xFF0A3D62), Color(0xFF1E5F74), Color(0xFF3C2A6A)),
        )
        AppUiStyle.MATERIAL_GLASS -> Brush.horizontalGradient(
            listOf(Color(0xFF382461), Color(0xFF533483), Color(0xFF29435C)),
        )
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(backdrop)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (style) {
            AppUiStyle.CLASSIC_FROST -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.86f))
                        .border(0.6.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier
                            .width(44.dp)
                            .height(22.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
                    )
                    Text(
                        "Frosted Bar",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(Icons.Rounded.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                }
            }

            AppUiStyle.CLASSIC_LIQUID_GLASS -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier
                            .width(56.dp)
                            .height(24.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.24f)),
                    )
                    Text("Lens Dock", style = MaterialTheme.typography.labelSmall, color = Color.White)
                    Icon(Icons.Rounded.Search, null, tint = Color.White, modifier = Modifier.size(16.dp))
                }
            }

            AppUiStyle.GLASS_HQ -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.White.copy(alpha = 0.26f),
                                    Color.White.copy(alpha = 0.10f),
                                    Color.White.copy(alpha = 0.20f),
                                ),
                            ),
                        )
                        .border(
                            width = 1.dp,
                            brush = Brush.verticalGradient(
                                0f to Color.White.copy(alpha = 0.65f),
                                0.5f to Color.White.copy(alpha = 0.10f),
                                1f to Color.White.copy(alpha = 0.45f),
                            ),
                            shape = CircleShape,
                        )
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier
                            .width(56.dp)
                            .height(24.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.22f))
                            .border(0.75.dp, Color.White.copy(alpha = 0.55f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Clear", style = MaterialTheme.typography.labelSmall, color = Color.White)
                    }
                    Text(
                        "Bevel + Rim + Tone",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                    )
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Search, null, tint = Color.White, modifier = Modifier.size(14.dp))
                    }
                }
            }

            AppUiStyle.MATERIAL_GLASS -> {
                val mg = materialGlassColorsFor(MaterialGlassPalette.EXPRESSIVE_LAVENDER, darkTheme = true)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(mg.containerColor.copy(alpha = 0.72f))
                            .border(0.9.dp, mg.rimColor.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Icon(Icons.Rounded.SkipPrevious, null, tint = mg.onContainerColor, modifier = Modifier.size(16.dp))
                        Box(
                            Modifier
                                .size(30.dp, 26.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(mg.accentColor),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.Pause, null, tint = mg.onAccentColor, modifier = Modifier.size(16.dp))
                        }
                        Icon(Icons.Rounded.SkipNext, null, tint = mg.onContainerColor, modifier = Modifier.size(16.dp))
                    }
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(mg.containerColor.copy(alpha = 0.78f))
                            .border(0.9.dp, mg.rimColor.copy(alpha = 0.55f), RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.PlayArrow, null, tint = mg.onContainerColor, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun GlassHqTintSelectorRow(
    selected: GlassHqTint,
    onSelect: (GlassHqTint) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
    ) {
        Text(
            text = "ティントカラー",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassHqTint.entries.forEach { tint ->
                val isSelected = tint == selected
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(
                            if (tint == GlassHqTint.NONE) MaterialTheme.colorScheme.surfaceVariant
                            else Color(tint.argb.toInt()),
                        )
                        .border(
                            width = if (isSelected) 2.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                            shape = CircleShape,
                        )
                        .clickable { onSelect(tint) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = tint.label,
                            tint = if (tint == GlassHqTint.NONE || tint == GlassHqTint.YELLOW) Color.Black else Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    } else if (tint == GlassHqTint.NONE) {
                        Icon(
                            imageVector = Icons.Rounded.Block,
                            contentDescription = tint.label,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MaterialGlassPaletteSelectorRow(
    selected: MaterialGlassPalette,
    onSelect: (MaterialGlassPalette) -> Unit,
) {
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
    val artworkSeed = LocalMaterialGlassArtworkSeed.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
    ) {
        Text(
            text = "M3E トナルカラーパレット",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MaterialGlassPalette.entries.forEach { palette ->
                val isSelected = palette == selected
                val mg = materialGlassColorsFor(palette, darkTheme, artworkSeed)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (isSelected) mg.accentColor.copy(alpha = 0.22f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        )
                        .border(
                            width = if (isSelected) 1.5.dp else 0.75.dp,
                            color = if (isSelected) mg.accentColor else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(14.dp),
                        )
                        .clickable { onSelect(palette) }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(mg.accentColor)
                            .border(2.dp, mg.containerColor, CircleShape),
                    )
                    Text(
                        text = palette.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
