package com.example.purerfscanner.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.ResolvedAntennaCell
import kotlin.math.ln

private data class SpectrumTick(val mhz: Double, val label: String)

private val SPECTRUM_TICKS = listOf(
    SpectrumTick(600.0, "600M"),
    SpectrumTick(850.0, "850M"),
    SpectrumTick(1900.0, "1.9G"),
    SpectrumTick(2500.0, "2.5G"),
    SpectrumTick(3700.0, "3.7G"),
    SpectrumTick(28000.0, "mmW")
)

private val MIN_LOG_MHZ = ln(580.0)
private val MAX_LOG_MHZ = ln(42000.0)

private fun freqToXFraction(mhz: Double): Float =
    ((ln(mhz.coerceIn(580.0, 42000.0)) - MIN_LOG_MHZ) / (MAX_LOG_MHZ - MIN_LOG_MHZ))
        .toFloat()
        .coerceIn(0.02f, 0.98f)

@Composable
internal fun SpectrumBandTimeline(
    isSweeping: Boolean,
    cells: List<ResolvedAntennaCell>
) {
    val cursorFrac = if (isSweeping) {
        val inf = rememberInfiniteTransition(label = "spectrumCursor")
        val animated by inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "cursorFrac"
        )
        animated
    } else {
        0f
    }

    val plottedPoints = remember(cells) {
        cells.mapNotNull { cell ->
            val mhz = cell.inference.spectrum?.downlinkMhz ?: return@mapNotNull null
            val dbm = cell.raw.primaryDbm ?: -115
            val strengthFrac = ((dbm + 130f) / 70f).coerceIn(0.18f, 1f)
            Triple(
                freqToXFraction(mhz),
                strengthFrac,
                RfColors.forCarrier(cell.inference.primaryGroup)
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(RfColors.BgDeep)
            .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
        ) {
            val w = size.width
            val baselineY = size.height - 4.dp.toPx()

            drawLine(
                color = RfColors.BorderHairline,
                start = Offset(0f, baselineY),
                end = Offset(w, baselineY),
                strokeWidth = 1.dp.toPx()
            )
            for (tick in SPECTRUM_TICKS) {
                val x = freqToXFraction(tick.mhz) * w
                drawLine(
                    color = RfColors.BorderHairline.copy(alpha = 0.6f),
                    start = Offset(x, 4.dp.toPx()),
                    end = Offset(x, baselineY),
                    strokeWidth = 1.dp.toPx()
                )
            }

            if (isSweeping) {
                val cx = cursorFrac * w
                val glowW = 36.dp.toPx()
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            Color.Transparent,
                            RfColors.AccentMint.copy(alpha = 0.25f),
                            Color.Transparent
                        ),
                        startX = cx - glowW / 2f,
                        endX = cx + glowW / 2f
                    ),
                    topLeft = Offset((cx - glowW / 2f).coerceAtLeast(0f), 0f),
                    size = Size(glowW.coerceAtMost(w), baselineY)
                )
                drawLine(
                    color = RfColors.AccentMint,
                    start = Offset(cx, 0f),
                    end = Offset(cx, baselineY),
                    strokeWidth = 1.5.dp.toPx()
                )
            }

            for ((xFrac, heightFrac, color) in plottedPoints) {
                val x = xFrac * w
                val topY = baselineY - (baselineY - 6.dp.toPx()) * heightFrac
                drawLine(
                    color = color.copy(alpha = 0.85f),
                    start = Offset(x, baselineY),
                    end = Offset(x, topY),
                    strokeWidth = 2.5.dp.toPx()
                )
                drawCircle(
                    color = color,
                    radius = 3.dp.toPx(),
                    center = Offset(x, topY)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            for (tick in SPECTRUM_TICKS) {
                Text(
                    text = tick.label,
                    color = RfColors.TextMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
internal fun PhaseSegmentBar(
    label: String,
    active: Boolean,
    done: Boolean,
    skipped: Boolean = false,
    modifier: Modifier = Modifier
) {
    val barColor = when {
        skipped -> RfColors.BorderHairline.copy(alpha = 0.45f)
        active -> RfColors.AccentMint
        done -> RfColors.AccentSky
        else -> RfColors.BorderHairline
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.5.dp)
                .clip(RoundedCornerShape(50))
                .background(barColor)
        )
        Text(
            text = label,
            color = when {
                skipped -> RfColors.TextMuted.copy(alpha = 0.45f)
                active -> RfColors.AccentMint
                done -> RfColors.TextSecondary
                else -> RfColors.TextMuted
            },
            fontSize = 9.5.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
