package com.example.purerfscanner.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.shizuku.ShizukuConnectionState

@Composable
internal fun InstrumentTopBar(
    state: PureRfUiState,
    showTechDiagnostics: Boolean,
    onToggleTechDiagnostics: () -> Unit,
    onCopyReport: () -> Unit
) {
    val shiz = state.shizuku
    val isSweeping = shiz.rilScanActive || shiz.state == ShizukuConnectionState.BINDING_USER_SERVICE

    val dotAlpha = if (isSweeping) {
        val inf = rememberInfiniteTransition(label = "topPulse")
        val animated by inf.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dotAlpha"
        )
        animated
    } else {
        1f
    }

    val statusDotColor = when {
        isSweeping -> RfColors.AccentMint
        shiz.state == ShizukuConnectionState.READY -> RfColors.AccentSky
        shiz.state == ShizukuConnectionState.PERMISSION_REQUIRED -> RfColors.AccentAmber
        else -> RfColors.TextMuted
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusDotColor.copy(alpha = dotAlpha))
                )
                Text(
                    text = "PURE-RF",
                    color = RfColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.4.sp
                )
                Text(
                    text = if (isSweeping) formatElapsedMmSs(shiz.rilElapsedSeconds) else state.lastScanTimeFormatted,
                    color = if (isSweeping) RfColors.AccentMint else RfColors.TextSecondary,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = if (isSweeping) FontWeight.Bold else FontWeight.Normal
                )
            }
            Text(
                text = "Zero-Network Baseband & NTN Analyzer",
                color = RfColors.TextMuted,
                fontSize = 11.sp
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (shiz.state == ShizukuConnectionState.READY) {
                UtilityActionPill(
                    label = if (showTechDiagnostics) "Hide Log" else "RIL Log",
                    active = showTechDiagnostics,
                    activeColor = RfColors.AccentSky,
                    onClick = onToggleTechDiagnostics
                )
            }
            if (state.allCells.isNotEmpty()) {
                UtilityActionPill(
                    label = "Copy",
                    active = false,
                    activeColor = RfColors.AccentSky,
                    onClick = onCopyReport
                )
            }
        }
    }
}

@Composable
private fun UtilityActionPill(
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) activeColor.copy(alpha = 0.16f) else RfColors.BgSurface)
            .border(
                width = 1.dp,
                color = if (active) activeColor.copy(alpha = 0.55f) else RfColors.BorderHairline,
                shape = RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = if (active) activeColor else RfColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private fun formatElapsedMmSs(seconds: Int): String {
    val mins = (seconds / 60).coerceAtLeast(0)
    val secs = (seconds % 60).coerceAtLeast(0)
    return "%02d:%02d".format(mins, secs)
}
