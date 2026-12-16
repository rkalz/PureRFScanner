package com.example.purerfscanner.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.ScanModeAssessment
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.SpectrumMath
import com.example.purerfscanner.shizuku.ShizukuConnectionState
import kotlin.math.ln

@Composable
fun PureRfScreen(viewModel: PureRfViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showTechDiagnostics by remember { mutableStateOf(false) }
    var expandedCellKeys by remember { mutableStateOf(setOf<String>()) }
    var expandedMnoGroups by remember { mutableStateOf(setOf<CarrierGroup>()) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionsResult()
    }

    val filteredCells = remember(
        state.allCells,
        state.simFilter,
        state.roleFilter,
        state.ratFilter,
        state.tierFilter,
        state.deduplicateCrossSimTwins
    ) {
        val base = state.allCells.filter { cell ->
            val simOk = when (state.simFilter) {
                SimFilter.ALL -> true
                SimFilter.SIM_1 -> cell.raw.simSlotIndex == 0
                SimFilter.SIM_2 -> cell.raw.simSlotIndex == 1
            }
            val roleOk = when (state.roleFilter) {
                RoleFilter.ALL -> true
                RoleFilter.SERVING -> cell.raw.connectionRole != ConnectionRole.NEIGHBOR
                RoleFilter.NEIGHBORS -> cell.raw.connectionRole == ConnectionRole.NEIGHBOR
            }
            val ratOk = state.ratFilter == null || cell.raw.rat == state.ratFilter
            val tierOk = state.tierFilter == null || cell.inference.tier == state.tierFilter
            simOk && roleOk && ratOk && tierOk
        }
        if (!state.deduplicateCrossSimTwins) {
            base
        } else {
            base.distinctBy { "${it.raw.rat}:${it.raw.arfcn ?: -1}:${it.raw.pciOrCode ?: -1}" }
        }
    }

    val groupedMnoCells = remember(filteredCells, state.subscriptions) {
        groupAndSortAntennae(
            cells = filteredCells,
            subscriptions = state.subscriptions
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = RfColors.BgDeep
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                InstrumentTopBar(
                    state = state,
                    showTechDiagnostics = showTechDiagnostics,
                    onToggleTechDiagnostics = { showTechDiagnostics = !showTechDiagnostics },
                    onToggleDemo = { viewModel.toggleDemoMode() },
                    onCopyReport = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Pure-RF Report", viewModel.buildPlainTextReport()))
                        Toast.makeText(context, "Copied RF report to clipboard", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            item {
                SpectrumSweepConsole(
                    state = state,
                    cells = state.allCells,
                    showTechDiagnostics = showTechDiagnostics,
                    onScanNow = { viewModel.triggerManualScan() },
                    onStopSweep = { viewModel.stopShizukuRilSweep() },
                    onClearSweep = { viewModel.clearShizukuRilSweep() },
                    onAuthorize = { viewModel.authorizeShizuku() },
                    onToggleContinuous = { viewModel.toggleContinuousScan() }
                )
            }

            if (!state.hasPermissions && !state.demoModeEnabled) {
                item {
                    PermissionPromptCard(
                        onGrant = {
                            permLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                    Manifest.permission.READ_PHONE_STATE
                                )
                            )
                        },
                        onTryDemo = { viewModel.toggleDemoMode() }
                    )
                }
            }

            if (state.warnings.isNotEmpty()) {
                item {
                    WarningsStrip(warnings = state.warnings)
                }
            }

            if (state.subscriptions.isNotEmpty()) {
                if (!state.scanModeAssessment.readiness.isOptimal) {
                    item {
                        ScanModeReadinessStrip(
                            assessment = state.scanModeAssessment,
                            onOpenNetworkSettings = { subId ->
                                openOperatorSelectionSettings(context, subId)
                            }
                        )
                    }
                }
                item {
                    DualSimSplitRow(
                        subscriptions = state.subscriptions,
                        onOpenSimSettings = { subId ->
                            openOperatorSelectionSettings(context, subId)
                        }
                    )
                }
            }

            if (state.allCells.isNotEmpty()) {
                item {
                    FilterAndSummaryBar(
                        state = state,
                        visibleCount = filteredCells.size,
                        mnoCount = groupedMnoCells.size,
                        onSimFilter = viewModel::setSimFilter,
                        onRoleFilter = viewModel::setRoleFilter,
                        onRatFilter = viewModel::setRatFilter,
                        onTierFilter = viewModel::setTierFilter,
                        onToggleDedup = viewModel::toggleDeduplicate
                    )
                }
            }

            for (group in groupedMnoCells) {
                val isGroupExpanded = group.carrierGroup in expandedMnoGroups
                item(key = "mno-header:${group.carrierGroup.name}") {
                    MnoHeaderRow(
                        group = group,
                        expanded = isGroupExpanded,
                        onToggleExpand = {
                            expandedMnoGroups = if (isGroupExpanded) {
                                expandedMnoGroups - group.carrierGroup
                            } else {
                                expandedMnoGroups + group.carrierGroup
                            }
                        }
                    )
                }
                if (isGroupExpanded) {
                    val primaryCellKey = group.cells.firstOrNull {
                        it.raw.connectionRole == ConnectionRole.PRIMARY_SERVING
                    }?.idKey
                    items(group.cells, key = { it.idKey }) { cell ->
                        val isExpanded = cell.idKey in expandedCellKeys
                        AntennaTelemetryRow(
                            cell = cell,
                            isPrimary = (cell.idKey == primaryCellKey),
                            expanded = isExpanded,
                            onToggleExpand = {
                                expandedCellKeys = if (isExpanded) {
                                    expandedCellKeys - cell.idKey
                                } else {
                                    expandedCellKeys + cell.idKey
                                }
                            }
                        )
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(28.dp))
            }
        }
    }
}

private fun formatElapsedMmSs(seconds: Int): String {
    val mins = (seconds / 60).coerceAtLeast(0)
    val secs = (seconds % 60).coerceAtLeast(0)
    return "%02d:%02d".format(mins, secs)
}

@Composable
private fun InstrumentTopBar(
    state: PureRfUiState,
    showTechDiagnostics: Boolean,
    onToggleTechDiagnostics: () -> Unit,
    onToggleDemo: () -> Unit,
    onCopyReport: () -> Unit
) {
    val shiz = state.shizuku
    val isSweeping = shiz.rilScanActive || shiz.state == ShizukuConnectionState.BINDING_USER_SERVICE

    val inf = rememberInfiniteTransition(label = "topPulse")
    val dotAlpha by inf.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dotAlpha"
    )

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
                        .background(statusDotColor.copy(alpha = if (isSweeping) dotAlpha else 1f))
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
            UtilityActionPill(
                label = if (state.demoModeEnabled) "Demo ON" else "Demo",
                active = state.demoModeEnabled,
                activeColor = RfColors.AccentAmber,
                onClick = onToggleDemo
            )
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
            .clickable { onClick() }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpectrumSweepConsole(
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

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(RfColors.BgSurface)
            .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Logarithmic Spectrum Band Analyzer (600 MHz -> 39 GHz)
        SpectrumBandTimeline(
            isSweeping = isSweeping,
            cells = cells
        )

        // 2. 3-Segment Phase Progress & Active Stage
        val phaseIndex = shiz.rilPhaseIndex.coerceIn(1, shiz.rilPhaseTotal.coerceAtLeast(1))
        val phaseTotal = shiz.rilPhaseTotal.coerceAtLeast(3)

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when {
                        isSweeping -> shiz.rilActiveStageLabel.ifBlank { "Sweeping 5G NR & LTE..." }
                        shiz.state == ShizukuConnectionState.READY ->
                            shiz.rilStatusMessage.ifBlank { "Ready — 5G NR first, then LTE & NTN" }
                        else -> shiz.rilStatusMessage
                    },
                    color = RfColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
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
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                PhaseSegmentBar(
                    label = "1 · Starlink B25",
                    active = isSweeping && phaseIndex == 1,
                    done = (!isSweeping && shiz.rilElapsedSeconds > 0) || phaseIndex > 1,
                    modifier = Modifier.weight(1f)
                )
                PhaseSegmentBar(
                    label = "2 · NTN S/L-Band",
                    active = isSweeping && phaseIndex == 2,
                    done = (!isSweeping && shiz.rilElapsedSeconds > 0) || phaseIndex > 2,
                    modifier = Modifier.weight(1f)
                )
                PhaseSegmentBar(
                    label = "3 · 5G NR / LTE",
                    active = isSweeping && phaseIndex >= 3,
                    done = !isSweeping && shiz.rilElapsedSeconds > 0,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 3. Primary Controls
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
                    Text(
                        text = "Scan All Now",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp
                    )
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
                    Text(
                        text = "Stop Sweep",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp
                    )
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
                    Text(
                        text = "Clear",
                        color = RfColors.TextSecondary,
                        fontSize = 12.5.sp
                    )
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
                Text("Authorize Shizuku Privileged Scanner", fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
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
                            text = "${pc.ratLabel}${pc.band?.let { " B$it" } ?: ""} · ${bwMhz} MHz${pc.pci?.let { " · PCI $it" } ?: ""}",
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

@Composable
private fun SpectrumBandTimeline(
    isSweeping: Boolean,
    cells: List<ResolvedAntennaCell>
) {
    val inf = rememberInfiniteTransition(label = "spectrumCursor")
    val cursorFrac by inf.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "cursorFrac"
    )

    // Log scale from 600 MHz to 40,000 MHz
    fun freqToXFrac(mhz: Double): Float {
        val minLog = ln(580.0)
        val maxLog = ln(42000.0)
        return ((ln(mhz.coerceIn(580.0, 42000.0)) - minLog) / (maxLog - minLog)).toFloat().coerceIn(0.02f, 0.98f)
    }

    val plottedPoints = remember(cells) {
        cells.mapNotNull { cell ->
            val mhz = cell.inference.spectrum?.downlinkMhz ?: return@mapNotNull null
            val dbm = cell.raw.primaryDbm ?: -115
            val strengthFrac = ((dbm + 130f) / 70f).coerceIn(0.18f, 1f)
            Triple(
                freqToXFrac(mhz),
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
            val h = size.height
            val baselineY = h - 4.dp.toPx()

            // Subtle baseline & tick grid
            drawLine(
                color = RfColors.BorderHairline,
                start = Offset(0f, baselineY),
                end = Offset(w, baselineY),
                strokeWidth = 1.dp.toPx()
            )
            val tickFreqs = listOf(600.0, 850.0, 1900.0, 2500.0, 3700.0, 28000.0)
            for (f in tickFreqs) {
                val x = freqToXFrac(f) * w
                drawLine(
                    color = RfColors.BorderHairline.copy(alpha = 0.6f),
                    start = Offset(x, 4.dp.toPx()),
                    end = Offset(x, baselineY),
                    strokeWidth = 1.dp.toPx()
                )
            }

            // Sweeping cursor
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

            // Plot detected bands as vertical signal stems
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
            listOf("600M", "850M", "1.9G", "2.5G", "3.7G", "mmW").forEach { lbl ->
                Text(
                    text = lbl,
                    color = RfColors.TextMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun PhaseSegmentBar(
    label: String,
    active: Boolean,
    done: Boolean,
    modifier: Modifier = Modifier
) {
    val barColor = when {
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

@Composable
private fun PermissionPromptCard(
    onGrant: () -> Unit,
    onTryDemo: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(RfColors.BgSurface)
            .border(1.dp, RfColors.AccentSky.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Radio Telemetry Permission Required",
            color = RfColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp
        )
        Text(
            text = "Android gates TelephonyManager cell & Dual-SIM APIs behind Location & Phone State permissions. Pure-RF never reads GPS, has zero INTERNET permission, and runs 100% locally.",
            color = RfColors.TextSecondary,
            fontSize = 12.5.sp,
            lineHeight = 17.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onGrant,
                colors = ButtonDefaults.buttonColors(
                    containerColor = RfColors.AccentSky,
                    contentColor = Color(0xFF04131D)
                ),
                shape = RoundedCornerShape(9.dp)
            ) {
                Text("Grant Radio Access", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = onTryDemo,
                shape = RoundedCornerShape(9.dp)
            ) {
                Text("Preview Demo", color = RfColors.AccentAmber)
            }
        }
    }
}

@Composable
private fun WarningsStrip(warnings: List<String>) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(RfColors.AccentAmber.copy(alpha = 0.10f))
            .border(1.dp, RfColors.AccentAmber.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for (w in warnings) {
                Text(
                    text = w,
                    color = Color(0xFFFDE68A),
                    fontSize = 11.5.sp,
                    lineHeight = 15.5.sp
                )
            }
        }
    }
}

private fun openOperatorSelectionSettings(context: Context, subId: Int?) {
    val candidates = buildList {
        add(
            Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS).apply {
                if (subId != null && subId >= 0) {
                    putExtra("android.provider.extra.SUB_ID", subId)
                    putExtra("sub_id", subId)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        add(
            Intent(Settings.ACTION_DATA_ROAMING_SETTINGS).apply {
                if (subId != null && subId >= 0) {
                    putExtra("android.provider.extra.SUB_ID", subId)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        add(Intent(Settings.ACTION_WIRELESS_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
    }
    for (intent in candidates) {
        if (runCatching { context.startActivity(intent) }.isSuccess) return
    }
    Toast.makeText(context, "Open Settings > Network & internet > SIMs to toggle Auto Network Select", Toast.LENGTH_LONG).show()
}

@Composable
private fun ScanModeReadinessStrip(
    assessment: ScanModeAssessment,
    onOpenNetworkSettings: (Int?) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(RfColors.BgSurface)
            .border(1.dp, RfColors.AccentAmber.copy(alpha = 0.40f), RoundedCornerShape(12.dp))
            .clickable { onOpenNetworkSettings(assessment.recommendedSubIdForSettings) }
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = assessment.headline,
                color = RfColors.AccentAmber,
                fontWeight = FontWeight.Bold,
                fontSize = 12.5.sp
            )
            Text(
                text = assessment.detail,
                color = RfColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "Settings ↗",
            color = RfColors.AccentAmber,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun DualSimSplitRow(
    subscriptions: List<SimSubscriptionSnapshot>,
    onOpenSimSettings: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (sub in subscriptions) {
            val simColor = if (sub.simSlotIndex == 0) RfColors.AccentSky else RfColors.AccentMint
            val modeColor = when (sub.selectionState) {
                NetworkSelectionState.MANUAL -> RfColors.AccentMint
                NetworkSelectionState.AUTO -> RfColors.AccentAmber
                NetworkSelectionState.UNKNOWN -> RfColors.TextMuted
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(RfColors.BgSurface)
                    .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(12.dp))
                    .clickable { onOpenSimSettings(sub.subscriptionId) }
                    .padding(11.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(simColor)
                        )
                        Text(
                            text = "SIM ${sub.simSlotIndex + 1}",
                            color = simColor,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        text = sub.dataRatLabel,
                        color = RfColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Text(
                    text = sub.networkOperatorName,
                    color = RfColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Text(
                    text = "${sub.networkPlmn ?: "—"} · ${sub.servingCount}S / ${sub.neighborCount}N",
                    color = RfColors.TextSecondary,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace
                )

                Text(
                    text = sub.selectionState.shortLabel,
                    color = modeColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun FilterAndSummaryBar(
    state: PureRfUiState,
    visibleCount: Int,
    mnoCount: Int,
    onSimFilter: (SimFilter) -> Unit,
    onRoleFilter: (RoleFilter) -> Unit,
    onRatFilter: (RatType?) -> Unit,
    onTierFilter: (InferenceTier?) -> Unit,
    onToggleDedup: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "INFRASTRUCTURE · $visibleCount TOWERS · $mnoCount OPERATORS",
                color = RfColors.TextSecondary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = if (state.deduplicateCrossSimTwins) "Dedup: ON" else "Per-SIM",
                color = RfColors.AccentSky,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onToggleDedup() }
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (state.subscriptions.size > 1) {
                InstrumentFilterPill("All SIMs", state.simFilter == SimFilter.ALL) { onSimFilter(SimFilter.ALL) }
                InstrumentFilterPill("SIM 1", state.simFilter == SimFilter.SIM_1) { onSimFilter(SimFilter.SIM_1) }
                InstrumentFilterPill("SIM 2", state.simFilter == SimFilter.SIM_2) { onSimFilter(SimFilter.SIM_2) }
            }
            InstrumentFilterPill("Serving", state.roleFilter == RoleFilter.SERVING) {
                onRoleFilter(if (state.roleFilter == RoleFilter.SERVING) RoleFilter.ALL else RoleFilter.SERVING)
            }
            InstrumentFilterPill("Neighbors", state.roleFilter == RoleFilter.NEIGHBORS) {
                onRoleFilter(if (state.roleFilter == RoleFilter.NEIGHBORS) RoleFilter.ALL else RoleFilter.NEIGHBORS)
            }
            InstrumentFilterPill("5G NR", state.ratFilter == RatType.NR) { onRatFilter(RatType.NR) }
            InstrumentFilterPill("LTE", state.ratFilter == RatType.LTE) { onRatFilter(RatType.LTE) }

            val tiers = listOf(
                InferenceTier.BROADCAST_PLMN,
                InferenceTier.SPECTRUM_EXCLUSIVE,
                InferenceTier.SHARED_CANDIDATES
            )
            for (tier in tiers) {
                InstrumentFilterPill(
                    label = tier.shortBadge,
                    selected = state.tierFilter == tier,
                    accent = RfColors.forTier(tier)
                ) {
                    onTierFilter(tier)
                }
            }
        }
    }
}

@Composable
private fun InstrumentFilterPill(
    label: String,
    selected: Boolean,
    accent: Color = RfColors.AccentSky,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) accent.copy(alpha = 0.18f) else RfColors.BgSurface)
            .border(
                width = 1.dp,
                color = if (selected) accent.copy(alpha = 0.65f) else RfColors.BorderHairline,
                shape = RoundedCornerShape(8.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = if (selected) accent else RfColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}

@Composable
private fun MnoHeaderRow(
    group: MnoAntennaGroup,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val carrierColor = RfColors.forCarrier(group.carrierGroup)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(RfColors.BgSurface)
            .border(
                width = 1.dp,
                color = if (group.isConnected) carrierColor.copy(alpha = 0.45f) else RfColors.BorderHairline,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onToggleExpand() }
            .padding(end = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left 4dp Carrier Accent Rail
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(48.dp)
                .background(carrierColor)
        )
        Spacer(modifier = Modifier.width(12.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Text(
                    text = group.displayName,
                    color = RfColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (group.isConnected) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(RfColors.AccentMint.copy(alpha = 0.16f))
                            .padding(horizontal = 6.dp, vertical = 1.5.dp)
                    ) {
                        Text(
                            text = "CONNECTED",
                            color = RfColors.AccentMint,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
            Text(
                text = "${group.cells.size} ${if (group.cells.size == 1) "band / tower" else "bands / towers"}",
                color = RfColors.TextSecondary,
                fontSize = 11.sp
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            group.headerDbm?.let { dbm ->
                Text(
                    text = "$dbm dBm",
                    color = RfColors.forDbm(dbm),
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                text = if (expanded) "▴" else "▾",
                color = RfColors.TextSecondary,
                fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun AntennaTelemetryRow(
    cell: ResolvedAntennaCell,
    isPrimary: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val raw = cell.raw
    val inf = cell.inference
    val carrierColor = RfColors.forCarrier(inf.primaryGroup)
    val isServing = raw.connectionRole != ConnectionRole.NEIGHBOR || raw.isRegistered
    val spec = inf.spectrum
    val bandLabel = spec?.bandLabel ?: if (raw.isFromShizukuRilScan) "PLMN" else "—"
    val ratDisplayLabel = SpectrumMath.carrierRatLabel(
        rat = raw.rat,
        carrierGroup = inf.primaryGroup,
        bandNumber = spec?.bandNumber,
        downlinkMhz = spec?.downlinkMhz
    )
    val bandTier = SpectrumMath.bandTierLabel(
        bandNumber = spec?.bandNumber,
        downlinkMhz = spec?.downlinkMhz
    )
    val bandTierColor = when (bandTier) {
        "Low" -> RfColors.AccentTeal
        "Mid" -> RfColors.AccentSky
        "High" -> RfColors.AccentAmber
        else -> RfColors.TextSecondary
    }
    val isRestricted = SpectrumMath.isRestrictedBand(
        bandNumber = spec?.bandNumber,
        primaryPlmn = raw.primaryPlmn,
        additionalPlmns = raw.additionalPlmns
    )
    val dbmColor = RfColors.forDbm(raw.primaryDbm)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (isServing) RfColors.BgElevated else RfColors.BgSubtle)
            .border(
                width = 1.dp,
                color = if (isServing) carrierColor.copy(alpha = 0.45f) else RfColors.BorderHairline,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable { onToggleExpand() }
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (isServing) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(RfColors.AccentMint)
                    )
                }
                Text(
                    text = ratDisplayLabel,
                    color = RfColors.TextPrimary,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 14.sp
                )
                TagChip(text = bandLabel, color = carrierColor)
                if (bandTier != null) {
                    TagChip(text = bandTier, color = bandTierColor)
                }
                if (isPrimary) {
                    TagChip(text = "PRIMARY", color = RfColors.AccentMint)
                }
                if (isRestricted) {
                    TagChip(text = "RESTRICTED", color = RfColors.AccentCoral)
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LinearSignalMeter(dbm = raw.primaryDbm, color = dbmColor)
                Text(
                    text = raw.primaryDbm?.let { "$it dBm" } ?: "PLMN",
                    color = dbmColor,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp
                )
                Text(
                    text = if (expanded) "▴" else "▾",
                    color = RfColors.TextMuted,
                    fontSize = 12.sp
                )
            }
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = RfColors.BorderHairline, thickness = 1.dp)
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = inf.headlineCarrier,
                        color = carrierColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp
                    )
                    if (spec != null) {
                        Text(
                            text = spec.subBlockLabel,
                            color = RfColors.TextSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                }
                TagChip(text = inf.tier.shortBadge, color = RfColors.forTier(inf.tier))
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Clean 2-column structured telemetry grid
            val telemetryRows = buildList {
                add("SIM / Role" to "${if (cell.alsoSeenOnSlots.size > 1) "SIM 1+2" else "SIM ${raw.simSlotIndex + 1}"} · ${raw.connectionRole.label}")
                inf.spectrum?.downlinkMhz?.let { add("Downlink" to "${SpectrumMath.formatMhz(it)} MHz") }
                raw.arfcn?.let { ch ->
                    val chName = when (raw.rat) {
                        RatType.NR -> "NR-ARFCN"
                        RatType.LTE -> "EARFCN"
                        RatType.WCDMA -> "UARFCN"
                        RatType.GSM -> "ARFCN"
                    }
                    add(chName to ch.toString())
                }
                raw.pciOrCode?.let { code ->
                    val lbl = when (raw.rat) {
                        RatType.NR, RatType.LTE -> "PCI"
                        RatType.WCDMA -> "PSC"
                        RatType.GSM -> "BSIC"
                    }
                    add(lbl to code.toString())
                }
                raw.bandwidthKhz?.let { add("Bandwidth" to "${SpectrumMath.formatMhz(it / 1000.0)} MHz") }
                raw.tacOrLac?.let { tac ->
                    val lbl = if (raw.rat == RatType.NR || raw.rat == RatType.LTE) "TAC" else "LAC"
                    add(lbl to tac.toString())
                }
                raw.cellIdentityLong?.let { cid ->
                    when (raw.rat) {
                        RatType.LTE -> add("eNB : Sec" to "${cid shr 8}:${cid and 0xFF}")
                        RatType.NR -> add("NCI" to cid.toString())
                        else -> add("Cell ID" to cid.toString())
                    }
                }
                raw.primaryPlmn?.let { add("SIB1 PLMN" to it) }
                if (inf.mocnPlmns.isNotEmpty()) {
                    add("Extra PLMNs" to inf.mocnPlmns.joinToString(", "))
                }
                if (raw.rsrqDb != null || raw.sinrDb != null) {
                    val q = listOfNotNull(
                        raw.rsrqDb?.let { "RSRQ $it dB" },
                        raw.sinrDb?.let { "SINR $it dB" }
                    ).joinToString(" · ")
                    add("Quality" to q)
                }
                raw.timingAdvance?.let { ta ->
                    add("Timing Adv" to "$ta (~${(ta * 78.12).toInt()}m)")
                }
                if (raw.isNtnSatellite) {
                    add("NTN Tech" to (raw.ntRadioTechnology?.constantName ?: "UNKNOWN"))
                    add("NTN Signal" to raw.ntnSignalStrengthLevel.constantName)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (pair in telemetryRows.chunked(2)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TelemetryGridCell(
                            label = pair[0].first,
                            value = pair[0].second,
                            modifier = Modifier.weight(1f)
                        )
                        if (pair.size > 1) {
                            TelemetryGridCell(
                                label = pair[1].first,
                                value = pair[1].second,
                                modifier = Modifier.weight(1f)
                            )
                        } else {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = inf.reasoning,
                color = RfColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
    }
}

@Composable
private fun TelemetryGridCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label.uppercase(),
            color = RfColors.TextMuted,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp
        )
        Text(
            text = value,
            color = RfColors.TextPrimary,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TagChip(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun LinearSignalMeter(dbm: Int?, color: Color) {
    val fillFrac = if (dbm == null) {
        0.15f
    } else {
        ((dbm + 130f) / 70f).coerceIn(0.08f, 1f)
    }
    Box(
        modifier = Modifier
            .width(36.dp)
            .height(5.dp)
            .clip(RoundedCornerShape(50))
            .background(RfColors.BorderHairline)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fillFrac)
                .fillMaxHeight()
                .clip(RoundedCornerShape(50))
                .background(color)
        )
    }
}
