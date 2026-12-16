package com.example.purerfscanner.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.rf.SpectrumMath
import com.example.purerfscanner.shizuku.RilSweepCatalog
import com.example.purerfscanner.shizuku.ShizukuConnectionState

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpectrumSweepConsole(
    state: PureRfUiState,
    cells: List<ResolvedAntennaCell>,
    showTechDiagnostics: Boolean,
    onScanNow: () -> Unit,
    onStopSweep: () -> Unit,
    onClearSweep: () -> Unit,
    onAuthorize: () -> Unit,
    onToggleContinuous: () -> Unit
) {
    val shiz = state.shizuku
    val isSweeping = shiz.rilScanActive || shiz.state == ShizukuConnectionState.BINDING_USER_SERVICE
    val phaseTotal = shiz.rilPhaseTotal.coerceAtLeast(RilPhase.TOTAL_COUNT)
    val phaseIndex = shiz.rilPhaseIndex.coerceIn(1, phaseTotal)
    val activeStage = remember(isSweeping, shiz.rilActiveStageLabel, shiz.state, state.allowedRats) {
        if (!isSweeping) {
            null
        } else {
            RilSweepCatalog.resolveStageByLabelOrId(shiz.rilActiveStageLabel)
                ?: if (shiz.state == ShizukuConnectionState.BINDING_USER_SERVICE || shiz.rilActiveStageLabel.isBlank()) {
                    RilSweepCatalog.firstEnabledStage(state.allowedRats)
                } else {
                    null
                }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(RfColors.BgSurface)
            .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SpectrumBandTimeline(
            isSweeping = isSweeping,
            activeStage = activeStage,
            cells = cells
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = when {
                            isSweeping -> shiz.rilActiveStageLabel.ifBlank {
                                if (RatType.NR in state.allowedRats) "Sweeping 5G NR & LTE..." else "Sweeping LTE..."
                            }
                            shiz.state == ShizukuConnectionState.READY ->
                                shiz.rilStatusMessage.ifBlank { "Ready for 5-phase RIL sweep" }
                            else -> shiz.rilStatusMessage
                        },
                        color = RfColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isSweeping && shiz.rilStageRemainingSeconds > 0) {
                        TagChip(
                            text = "${shiz.rilStageRemainingSeconds}s",
                            color = RfColors.AccentMint
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${cells.size} cells",
                    color = RfColors.TextSecondary,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                for (phase in RilPhase.entries) {
                    val phaseEnabled = phase.isEnabledFor(state.allowedRats)
                    PhaseSegmentBar(
                        label = phase.barLabel,
                        active = phaseEnabled && isSweeping && phaseIndex == phase.number,
                        done = phaseEnabled && ((!isSweeping && shiz.rilElapsedSeconds > 0) || phaseIndex > phase.number),
                        skipped = !phaseEnabled,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!isSweeping) {
                Button(
                    onClick = onScanNow,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RfColors.TextPrimary,
                        contentColor = RfColors.BgDeep
                    ),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(vertical = 10.dp)
                ) {
                    Text(text = "Scan All Now", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                }
            } else {
                Button(
                    onClick = onStopSweep,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RfColors.AccentCoral.copy(alpha = 0.18f),
                        contentColor = RfColors.AccentCoral
                    ),
                    border = BorderStroke(1.dp, RfColors.AccentCoral.copy(alpha = 0.6f)),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(vertical = 10.dp)
                ) {
                    Text(text = "Stop Sweep", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                }
            }

            OutlinedButton(
                onClick = onToggleContinuous,
                border = BorderStroke(
                    1.dp,
                    if (state.continuousScanEnabled) RfColors.AccentMint.copy(alpha = 0.7f) else RfColors.BorderHairline
                ),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    text = if (state.continuousScanEnabled) "Continuous: ON" else "Continuous",
                    color = if (state.continuousScanEnabled) RfColors.AccentMint else RfColors.TextSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (shiz.rilDiscoveredCount > 0 && !isSweeping) {
                OutlinedButton(
                    onClick = onClearSweep,
                    border = BorderStroke(1.dp, RfColors.BorderHairline),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(text = "Clear", color = RfColors.TextSecondary, fontSize = 12.5.sp)
                }
            }
        }

        if (shiz.state == ShizukuConnectionState.PERMISSION_REQUIRED) {
            Button(
                onClick = onAuthorize,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = RfColors.AccentAmber,
                    contentColor = Color(0xFF1A1100)
                ),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Authorize Shizuku RIL Scanner", fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
            }
        }

        if (shiz.physicalChannels.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (pc in shiz.physicalChannels.take(6)) {
                    val bwMhz = SpectrumMath.formatMhz(pc.bandwidthKhz / 1000.0)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(RfColors.BgElevated)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "${pc.ratLabel}${pc.band?.let { " B$it" } ?: ""} · $bwMhz MHz${pc.pci?.let { " · PCI $it" } ?: ""}",
                            color = RfColors.TextSecondary,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        if (showTechDiagnostics) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(RfColors.BgDeep)
                    .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Text(
                    text = buildString {
                        appendLine(shiz.rilStatusMessage)
                        if (shiz.modemFiDiagnostics.isNotEmpty()) {
                            append(shiz.modemFiDiagnostics)
                        }
                    }.trim(),
                    color = RfColors.AccentSky,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}
