package com.btrelay.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btrelay.app.model.SurroundMode
import com.btrelay.app.ui.theme.AccentAmber
import com.btrelay.app.ui.theme.AccentCyan
import com.btrelay.app.ui.theme.AccentGreen
import com.btrelay.app.ui.theme.AccentRed
import com.btrelay.app.ui.theme.BorderSubtle
import com.btrelay.app.ui.theme.SurfaceDark
import com.btrelay.app.ui.theme.SurfaceElevated
import com.btrelay.app.ui.theme.TextMuted
import com.btrelay.app.ui.theme.TextPrimary

@Composable
fun StereoLevelMeter(
    left: Float,
    right: Float,
    isMuted: Boolean,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MeterRow(label = "L", level = if (isMuted) 0f else left)
        MeterRow(label = "R", level = if (isMuted) 0f else right)
    }
}

@Composable
fun SurroundLevelMeter(
    levels: List<Float>,
    mode: SurroundMode,
    isMuted: Boolean,
    modifier: Modifier = Modifier
) {
    val labels = when (mode) {
        SurroundMode.SURROUND_7_1 -> listOf("FL", "FR", "C", "LFE", "SL", "SR", "RL", "RR")
        SurroundMode.SURROUND_2_1 -> listOf("FL", "FR", "LFE")
        SurroundMode.SUBWOOFER_ONLY -> listOf("LFE")
        else -> listOf("FL", "FR", "C", "LFE", "SL", "SR")
    }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { idx, label ->
            val raw = if (isMuted) 0f else levels.getOrElse(idx) { 0f }
            val accent = when (label) {
                "LFE" -> AccentAmber
                "C" -> AccentCyan
                else -> AccentGreen
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.width(28.dp)
                )
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(10.dp)
                ) {
                    val segments = 20
                    val gap = 3.dp.toPx()
                    val segWidth = (size.width - gap * (segments - 1)) / segments
                    val activeCount = (raw.coerceIn(0f, 1f) * segments).toInt()
                    for (i in 0 until segments) {
                        val frac = i.toFloat() / segments
                        val lit = when {
                            frac > 0.85f -> AccentRed
                            else -> accent
                        }
                        drawRoundRect(
                            color = if (i < activeCount) lit else SurfaceElevated,
                            topLeft = Offset(i * (segWidth + gap), 0f),
                            size = Size(segWidth, size.height),
                            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MeterRow(label: String, level: Float) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = TextMuted,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(14.dp)
        )
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(14.dp)
        ) {
            val segments = 28
            val gap = 4.dp.toPx()
            val segWidth = (size.width - gap * (segments - 1)) / segments
            val activeCount = (level.coerceIn(0f, 1f) * segments).toInt()
            for (i in 0 until segments) {
                val frac = i.toFloat() / segments
                val litColor = when {
                    frac > 0.85f -> AccentRed
                    frac > 0.65f -> AccentAmber
                    else -> AccentGreen
                }
                val color = if (i < activeCount) litColor else SurfaceElevated
                drawRoundRect(
                    color = color,
                    topLeft = Offset(i * (segWidth + gap), 0f),
                    size = Size(segWidth, size.height),
                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                )
            }
        }
    }
}

@Composable
fun SignalPipelineCard(
    inputLabel: String,
    isActive: Boolean,
    connectedOutputsCount: Int,
    statusText: String,
    modifier: Modifier = Modifier
) {
    val activeColor = if (isActive) AccentCyan else TextMuted
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, if (isActive) AccentCyan.copy(alpha = 0.45f) else BorderSubtle)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                PipelineNode(
                    icon = Icons.Rounded.Tv,
                    title = "Source",
                    subtitle = inputLabel,
                    tint = if (isActive) AccentCyan else TextMuted,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = null,
                    tint = activeColor.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp)
                )
                PipelineNode(
                    icon = Icons.Rounded.Smartphone,
                    title = "Phone Hub",
                    subtitle = if (isActive) "Relaying" else "Standby",
                    tint = if (isActive) AccentGreen else TextMuted,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = null,
                    tint = activeColor.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp)
                )
                PipelineNode(
                    icon = Icons.Rounded.Headphones,
                    title = "Outputs",
                    subtitle = "$connectedOutputsCount active",
                    tint = if (connectedOutputsCount > 0 && isActive) AccentCyan else TextMuted,
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        Brush.horizontalGradient(
                            if (isActive) listOf(AccentCyan.copy(alpha = 0.14f), AccentGreen.copy(alpha = 0.08f))
                            else listOf(SurfaceElevated, SurfaceElevated)
                        )
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (isActive) AccentGreen else TextMuted)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isActive) TextPrimary else TextMuted,
                        maxLines = 2
                    )
                }
            }
        }
    }
}

@Composable
private fun PipelineNode(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = title,
            fontSize = 11.sp,
            color = TextMuted,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = subtitle,
            fontSize = 12.sp,
            color = TextPrimary,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
fun SectionHeader(title: String, subtitle: String? = null) {
    Column(modifier = Modifier.padding(top = 6.dp, bottom = 4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary,
            fontWeight = FontWeight.Bold
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted
            )
        }
    }
}

@Composable
fun StatusPill(label: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = color
        )
    }
}
