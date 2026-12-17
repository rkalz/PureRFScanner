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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.shizuku.RilStage
import kotlin.math.ln

private data class SpectrumTick(val mhz: Double, val label: String)

internal data class SpectrumTierSection(
    val label: String,
    val startFrac: Float,
    val endFrac: Float,
    val shadedBackdrop: Boolean
) {
    val widthFrac: Float
        get() = endFrac - startFrac
}

internal data class SweepWindow(
    val startFrac: Float,
    val endFrac: Float
) {
    val widthFrac: Float
        get() = endFrac - startFrac
}

internal enum class PinRole(val sortRank: Int) {
    NEIGHBOR(0),
    SECONDARY_SERVING(1),
    PRIMARY_SERVING(2);

    val isConnected: Boolean
        get() = this != NEIGHBOR
}

internal data class PlottedCellPin(
    val xFrac: Float,
    val strengthFrac: Float,
    val lineColor: Color,
    val role: PinRole
) {
    val isConnected: Boolean
        get() = role.isConnected
}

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

private const val LOW_MID_BOUNDARY_MHZ = 1000.0
private const val MID_HI_BOUNDARY_MHZ = 24000.0
private const val MIN_AXIS_FRAC = 0.015f
private const val MAX_AXIS_FRAC = 0.985f
private const val DEFAULT_MIN_SWEEP_WINDOW_FRAC = 0.055f
private const val RAW_CLUSTER_MERGE_GAP_FRAC = 0.008f
private const val EXPANDED_WINDOW_MERGE_GAP_FRAC = 0.004f

internal fun freqToXFraction(mhz: Double): Float =
    ((ln(mhz.coerceIn(580.0, 42000.0)) - MIN_LOG_MHZ) / (MAX_LOG_MHZ - MIN_LOG_MHZ))
        .toFloat()
        .coerceIn(0.02f, 0.98f)

internal fun buildSpectrumTierSections(): List<SpectrumTierSection> {
    val lowEnd = freqToXFraction(LOW_MID_BOUNDARY_MHZ)
    val midEnd = freqToXFraction(MID_HI_BOUNDARY_MHZ)
    return listOf(
        SpectrumTierSection(label = "LOW", startFrac = 0f, endFrac = lowEnd, shadedBackdrop = true),
        SpectrumTierSection(label = "MID", startFrac = lowEnd, endFrac = midEnd, shadedBackdrop = false),
        SpectrumTierSection(label = "HI", startFrac = midEnd, endFrac = 1f, shadedBackdrop = true)
    )
}

/**
 * Converts active 3GPP downlink MHz intervals into one or more logarithmic x-axis sweep windows.
 */
internal fun computeSweepWindows(
    mhzRanges: List<ClosedFloatingPointRange<Double>>,
    minWindowFrac: Float = DEFAULT_MIN_SWEEP_WINDOW_FRAC
): List<SweepWindow> {
    if (mhzRanges.isEmpty()) {
        return listOf(SweepWindow(0.02f, 0.98f))
    }

    val rawSorted = mhzRanges
        .map { r ->
            val s = freqToXFraction(r.start)
            val e = freqToXFraction(r.endInclusive).coerceAtLeast(s)
            s to e
        }
        .sortedBy { it.first }

    val rawMerged = ArrayList<Pair<Float, Float>>(rawSorted.size)
    for ((s, e) in rawSorted) {
        val last = rawMerged.lastOrNull()
        if (last != null && s <= last.second + RAW_CLUSTER_MERGE_GAP_FRAC) {
            rawMerged[rawMerged.lastIndex] = last.first to maxOf(last.second, e)
        } else {
            rawMerged += s to e
        }
    }

    val expanded = rawMerged.map { (s, e) ->
        val span = e - s
        if (span >= minWindowFrac) {
            s.coerceIn(MIN_AXIS_FRAC, MAX_AXIS_FRAC) to e.coerceIn(MIN_AXIS_FRAC, MAX_AXIS_FRAC)
        } else {
            val mid = (s + e) * 0.5f
            var winStart = mid - minWindowFrac * 0.5f
            var winEnd = mid + minWindowFrac * 0.5f
            if (winStart < MIN_AXIS_FRAC) {
                winEnd = (winEnd + (MIN_AXIS_FRAC - winStart)).coerceAtMost(MAX_AXIS_FRAC)
                winStart = MIN_AXIS_FRAC
            } else if (winEnd > MAX_AXIS_FRAC) {
                winStart = (winStart - (winEnd - MAX_AXIS_FRAC)).coerceAtLeast(MIN_AXIS_FRAC)
                winEnd = MAX_AXIS_FRAC
            }
            winStart to winEnd
        }
    }

    val finalWindows = ArrayList<SweepWindow>(expanded.size)
    for ((s, e) in expanded) {
        val last = finalWindows.lastOrNull()
        if (last != null && s <= last.endFrac + EXPANDED_WINDOW_MERGE_GAP_FRAC) {
            finalWindows[finalWindows.lastIndex] = SweepWindow(last.startFrac, maxOf(last.endFrac, e))
        } else {
            finalWindows += SweepWindow(s, e)
        }
    }
    return finalWindows
}

internal fun buildPlottedCellPins(cells: List<ResolvedAntennaCell>): List<PlottedCellPin> =
    cells.mapNotNull { cell ->
        val mhz = cell.inference.spectrum?.downlinkMhz ?: return@mapNotNull null
        val dbm = cell.raw.primaryDbm ?: -115
        val strengthFrac = ((dbm + 130f) / 70f).coerceIn(0.18f, 1f)
        val pinRole = when {
            cell.raw.connectionRole == ConnectionRole.PRIMARY_SERVING -> PinRole.PRIMARY_SERVING
            cell.raw.isServingOrRegistered -> PinRole.SECONDARY_SERVING
            else -> PinRole.NEIGHBOR
        }
        PlottedCellPin(
            xFrac = freqToXFraction(mhz),
            strengthFrac = strengthFrac,
            lineColor = RfColors.forCarrier(cell.inference.primaryGroup),
            role = pinRole
        )
    }.sortedWith(compareBy<PlottedCellPin> { it.role.sortRank }.thenBy { it.strengthFrac })

internal fun DrawScope.drawDiamond(center: Offset, radiusPx: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x, center.y - radiusPx)
        lineTo(center.x + radiusPx, center.y)
        lineTo(center.x, center.y + radiusPx)
        lineTo(center.x - radiusPx, center.y)
        close()
    }
    drawPath(path = path, color = color)
}

@Composable
internal fun SpectrumBandTimeline(
    isSweeping: Boolean,
    activeStage: RilStage?,
    cells: List<ResolvedAntennaCell>
) {
    val cursorFrac = if (isSweeping) {
        val inf = rememberInfiniteTransition(label = "spectrumCursor")
        val animated by inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1450, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "cursorFrac"
        )
        animated
    } else {
        0f
    }

    val sweepWindows = remember(isSweeping, activeStage?.id) {
        if (!isSweeping) {
            emptyList()
        } else {
            computeSweepWindows(activeStage?.downlinkMhzRanges().orEmpty())
        }
    }

    val tierSections = remember { buildSpectrumTierSections() }
    val plottedPoints = remember(cells) { buildPlottedCellPins(cells) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(RfColors.BgDeep)
            .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
        ) {
            // Transparent LOW / MID / HI band-tier watermark sections behind sweep bars and pins
            Row(
                modifier = Modifier
                    .matchParentSize()
                    .padding(bottom = 4.dp)
            ) {
                for (section in tierSections) {
                    Box(
                        modifier = Modifier
                            .weight(section.widthFrac)
                            .height(42.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = section.label,
                            color = RfColors.TextPrimary.copy(alpha = 0.19f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 0.9.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            Canvas(modifier = Modifier.matchParentSize()) {
                val w = size.width
                val baselineY = size.height - 4.dp.toPx()
                val dividerDash = PathEffect.dashPathEffect(
                    floatArrayOf(3.dp.toPx(), 2.5.dp.toPx()),
                    0f
                )

                for (section in tierSections) {
                    if (section.shadedBackdrop) {
                        val sx = section.startFrac * w
                        val sw = section.widthFrac * w
                        drawRect(
                            color = Color.White.copy(alpha = 0.022f),
                            topLeft = Offset(sx, 0f),
                            size = Size(sw, baselineY)
                        )
                    }
                    if (section.startFrac > 0f) {
                        val bx = section.startFrac * w
                        drawLine(
                            color = RfColors.BorderStrong.copy(alpha = 0.65f),
                            start = Offset(bx, 1.dp.toPx()),
                            end = Offset(bx, baselineY),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = dividerDash
                        )
                    }
                }

                drawLine(
                    color = RfColors.BorderHairline,
                    start = Offset(0f, baselineY),
                    end = Offset(w, baselineY),
                    strokeWidth = 1.dp.toPx()
                )
                for (tick in SPECTRUM_TICKS) {
                    val x = freqToXFraction(tick.mhz) * w
                    drawLine(
                        color = RfColors.BorderHairline.copy(alpha = 0.42f),
                        start = Offset(x, baselineY - 7.dp.toPx()),
                        end = Offset(x, baselineY),
                        strokeWidth = 1.dp.toPx()
                    )
                }

                if (isSweeping) {
                    for (win in sweepWindows) {
                        val x0 = win.startFrac * w
                        val x1 = win.endFrac * w
                        val winW = (x1 - x0).coerceAtLeast(2f)

                        drawRect(
                            color = RfColors.AccentMint.copy(alpha = 0.075f),
                            topLeft = Offset(x0, 0f),
                            size = Size(winW, baselineY)
                        )
                        drawLine(
                            color = RfColors.AccentMint.copy(alpha = 0.55f),
                            start = Offset(x0, baselineY),
                            end = Offset(x1, baselineY),
                            strokeWidth = 1.5.dp.toPx()
                        )

                        val cx = x0 + cursorFrac * winW
                        val glowHalf = (winW * 0.45f).coerceIn(8.dp.toPx(), 20.dp.toPx())
                        val glowLeft = (cx - glowHalf).coerceAtLeast(x0)
                        val glowRight = (cx + glowHalf).coerceAtMost(x1)
                        if (glowRight > glowLeft) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        RfColors.AccentMint.copy(alpha = 0.30f),
                                        Color.Transparent
                                    ),
                                    startX = cx - glowHalf,
                                    endX = cx + glowHalf
                                ),
                                topLeft = Offset(glowLeft, 0f),
                                size = Size(glowRight - glowLeft, baselineY)
                            )
                        }
                        drawLine(
                            color = RfColors.AccentMint,
                            start = Offset(cx, 0f),
                            end = Offset(cx, baselineY),
                            strokeWidth = 1.5.dp.toPx()
                        )
                    }
                }

                for (pin in plottedPoints) {
                    val x = pin.xFrac * w
                    val topY = baselineY - (baselineY - 6.dp.toPx()) * pin.strengthFrac
                    val tip = Offset(x, topY)
                    drawLine(
                        color = if (pin.isConnected) pin.lineColor else pin.lineColor.copy(alpha = 0.82f),
                        start = Offset(x, baselineY),
                        end = tip,
                        strokeWidth = (if (pin.isConnected) 2.8.dp else 2.4.dp).toPx()
                    )
                    when (pin.role) {
                        PinRole.PRIMARY_SERVING -> {
                            // PCell: solid green diamond with dark collar
                            drawDiamond(center = tip, radiusPx = 5.6.dp.toPx(), color = RfColors.BgDeep)
                            drawDiamond(center = tip, radiusPx = 4.4.dp.toPx(), color = RfColors.AccentMint)
                        }
                        PinRole.SECONDARY_SERVING -> {
                            // SCell (CA / EN-DC / NR-DC): solid green circle with dark collar
                            drawCircle(
                                color = RfColors.BgDeep,
                                radius = 4.6.dp.toPx(),
                                center = tip
                            )
                            drawCircle(
                                color = RfColors.AccentMint,
                                radius = 3.5.dp.toPx(),
                                center = tip
                            )
                        }
                        PinRole.NEIGHBOR -> {
                            drawCircle(
                                color = pin.lineColor,
                                radius = 2.7.dp.toPx(),
                                center = tip
                            )
                        }
                    }
                }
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
