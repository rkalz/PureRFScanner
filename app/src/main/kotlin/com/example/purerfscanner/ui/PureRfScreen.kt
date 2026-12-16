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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.example.purerfscanner.rf.PlmnRegistry
import com.example.purerfscanner.rf.SpectrumMath
import com.example.purerfscanner.shizuku.ShizukuConnectionState
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun PureRfScreen(viewModel: PureRfViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showAuditDetails by remember { mutableStateOf(false) }
    var showTechDiagnostics by remember { mutableStateOf(false) }
    var expandedCellKeys by remember { mutableStateOf(setOf<String>()) }
    var collapsedMnoGroups by remember { mutableStateOf(setOf<CarrierGroup>()) }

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

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = RfColors.BgDeep
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                TopHeaderSection(
                    state = state,
                    onScanNow = { viewModel.triggerManualScan() },
                    onToggleDemo = { viewModel.toggleDemoMode() },
                    onCopyReport = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Pure-RF Report", viewModel.buildPlainTextReport()))
                        Toast.makeText(context, "Copied RF report to clipboard", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            item {
                ShizukuRilPanel(
                    state = state,
                    showTechDiagnostics = showTechDiagnostics,
                    onToggleTechDiagnostics = { showTechDiagnostics = !showTechDiagnostics },
                    onAuthorize = { viewModel.authorizeShizuku() },
                    onStartSweep = { viewModel.startShizukuRilSweep() },
                    onStopSweep = { viewModel.stopShizukuRilSweep() },
                    onClearSweep = { viewModel.clearShizukuRilSweep() }
                )
            }

            item {
                SecurityAndCacheStrip(
                    state = state,
                    expanded = showAuditDetails,
                    onToggleExpand = { showAuditDetails = !showAuditDetails },
                    onClearCache = { viewModel.clearRfCache() }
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
                    WarningsBanner(warnings = state.warnings)
                }
            }

            if (state.subscriptions.isNotEmpty()) {
                item {
                    ScanModeReadinessCard(
                        assessment = state.scanModeAssessment,
                        onOpenNetworkSettings = { subId ->
                            openOperatorSelectionSettings(context, subId)
                        }
                    )
                }
                item {
                    DualSimOverviewRow(
                        subscriptions = state.subscriptions,
                        onOpenSimSettings = { subId ->
                            openOperatorSelectionSettings(context, subId)
                        }
                    )
                }
            }

            if (state.allCells.isNotEmpty()) {
                item {
                    TierBreakdownAndFilters(
                        state = state,
                        visibleCount = filteredCells.size,
                        onSimFilter = viewModel::setSimFilter,
                        onRoleFilter = viewModel::setRoleFilter,
                        onRatFilter = viewModel::setRatFilter,
                        onTierFilter = viewModel::setTierFilter,
                        onToggleDedup = viewModel::toggleDeduplicate
                    )
                }
            }

            val groupedMnoCells = groupAndSortAntennae(filteredCells, state.subscriptions)
            for (group in groupedMnoCells) {
                val isGroupExpanded = group.carrierGroup !in collapsedMnoGroups
                item(key = "mno-header:${group.carrierGroup.name}") {
                    MnoGroupHeader(
                        group = group,
                        expanded = isGroupExpanded,
                        onToggleExpand = {
                            collapsedMnoGroups = if (isGroupExpanded) {
                                collapsedMnoGroups + group.carrierGroup
                            } else {
                                collapsedMnoGroups - group.carrierGroup
                            }
                        }
                    )
                }
                if (isGroupExpanded) {
                    items(group.cells, key = { it.idKey }) { cell ->
                        val isExpanded = cell.idKey in expandedCellKeys
                        AntennaTelemetryCard(
                            cell = cell,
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
                Spacer(modifier = Modifier.height(24.dp))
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
private fun TopHeaderSection(
    state: PureRfUiState,
    onScanNow: () -> Unit,
    onToggleDemo: () -> Unit,
    onCopyReport: () -> Unit
) {
    val rilSweeping = state.shizuku.rilScanActive ||
        state.shizuku.state == ShizukuConnectionState.BINDING_USER_SERVICE

    val inf = rememberInfiniteTransition(label = "topScanBar")
    val sweepFrac by inf.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweepFrac"
    )
    val beaconAlpha by inf.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 550, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "beaconAlpha"
    )

    val accentColor = if (rilSweeping) RfColors.AccentEmerald else RfColors.AccentCyan

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(RfColors.BgCard)
            .border(
                width = if (rilSweeping) 1.3.dp else 1.dp,
                color = if (rilSweeping) RfColors.AccentEmerald.copy(alpha = 0.65f) else RfColors.BorderSubtle,
                shape = RoundedCornerShape(14.dp)
            )
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(18.dp)) {
                        if (rilSweeping) {
                            Box(
                                modifier = Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(accentColor.copy(alpha = beaconAlpha * 0.30f))
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(accentColor)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Pure-RF Infrastructure & NTN Scanner",
                        color = RfColors.TextPrimary,
                        fontSize = 17.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (rilSweeping) {
                        "MNO + NTN SWEEP IN PROGRESS (${formatElapsedMmSs(state.shizuku.rilElapsedSeconds)})"
                    } else {
                        "ON-DEMAND SWEEP • Last scan ${state.lastScanTimeFormatted}"
                    },
                    color = if (rilSweeping) RfColors.AccentEmerald else RfColors.TextSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = if (rilSweeping) FontWeight.SemiBold else FontWeight.Normal
                )
            }

            if (rilSweeping) {
                BadgePill(
                    text = "SWEEPING P${state.shizuku.rilPhaseIndex}/${state.shizuku.rilPhaseTotal}",
                    color = RfColors.AccentEmerald
                )
            }
        }

        if (rilSweeping) {
            Spacer(modifier = Modifier.height(10.dp))
            AnimatedSpectrumActivityBar(
                progressFraction = sweepFrac,
                primaryColor = RfColors.AccentEmerald,
                secondaryColor = RfColors.AccentCyan,
                heightDp = 5
            )
        }

        Spacer(modifier = Modifier.height(11.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onScanNow,
                colors = ButtonDefaults.buttonColors(
                    containerColor = RfColors.AccentCyan,
                    contentColor = Color(0xFF03131D)
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    text = "Scan All Now",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }

            OutlinedButton(
                onClick = onToggleDemo,
                border = BorderStroke(
                    1.dp,
                    if (state.demoModeEnabled) RfColors.AccentAmber else RfColors.BorderSubtle
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    text = if (state.demoModeEnabled) "Demo RF: ON" else "Demo RF",
                    color = if (state.demoModeEnabled) RfColors.AccentAmber else RfColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (state.allCells.isNotEmpty()) {
                OutlinedButton(
                    onClick = onCopyReport,
                    border = BorderStroke(1.dp, RfColors.BorderSubtle),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Copy Log",
                        color = RfColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimatedSpectrumActivityBar(
    progressFraction: Float,
    primaryColor: Color,
    secondaryColor: Color,
    heightDp: Int = 5
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(50))
            .background(Color(0xFF0A1220))
    ) {
        val w = size.width
        val h = size.height
        val shuttleWidth = w * 0.36f
        val startX = (w + shuttleWidth) * progressFraction - shuttleWidth
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    Color.Transparent,
                    secondaryColor.copy(alpha = 0.65f),
                    primaryColor,
                    secondaryColor.copy(alpha = 0.65f),
                    Color.Transparent
                ),
                startX = startX,
                endX = startX + shuttleWidth
            ),
            topLeft = Offset(startX.coerceAtLeast(0f), 0f),
            size = Size(
                width = (startX + shuttleWidth).coerceAtMost(w) - startX.coerceAtLeast(0f),
                height = h
            ),
            cornerRadius = CornerRadius(h / 2f, h / 2f)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShizukuRilPanel(
    state: PureRfUiState,
    showTechDiagnostics: Boolean,
    onToggleTechDiagnostics: () -> Unit,
    onAuthorize: () -> Unit,
    onStartSweep: () -> Unit,
    onStopSweep: () -> Unit,
    onClearSweep: () -> Unit
) {
    val shiz = state.shizuku
    val isActivelySweeping = shiz.rilScanActive || shiz.state == ShizukuConnectionState.BINDING_USER_SERVICE

    val borderColor = when (shiz.state) {
        ShizukuConnectionState.READY -> if (shiz.rilScanActive) RfColors.AccentEmerald else RfColors.AccentViolet
        ShizukuConnectionState.PERMISSION_REQUIRED -> RfColors.AccentAmber
        ShizukuConnectionState.BINDING_USER_SERVICE -> RfColors.AccentCyan
        ShizukuConnectionState.NOT_RUNNING -> RfColors.BorderSubtle
    }

    val detectedCarrierGroups = remember(state.allCells, shiz.rilDiscoveredPlmns) {
        val groups = linkedSetOf<CarrierGroup>()
        for (c in state.allCells) {
            val g = c.inference.primaryGroup
            if (g != CarrierGroup.MULTIPLE && g != CarrierGroup.UNKNOWN) {
                groups += g
            }
        }
        for (plmn in shiz.rilDiscoveredPlmns) {
            PlmnRegistry.resolve(plmn)?.group?.let { groups += it }
        }
        groups
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isActivelySweeping) Color(0xFF0C1A24) else Color(0xFF111629))
            .border(
                width = if (isActivelySweeping) 1.5.dp else 1.2.dp,
                color = borderColor.copy(alpha = if (isActivelySweeping) 0.85f else 0.65f),
                shape = RoundedCornerShape(14.dp)
            )
            .padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BadgePill(
                    text = when (shiz.state) {
                        ShizukuConnectionState.READY ->
                            if (shiz.rilScanActive) "SWEEPING MNO + NTN" else "UNIFIED RIL READY"
                        ShizukuConnectionState.PERMISSION_REQUIRED -> "SHIZUKU DETECTED"
                        ShizukuConnectionState.BINDING_USER_SERVICE -> "STARTING DAEMON..."
                        ShizukuConnectionState.NOT_RUNNING -> "SHIZUKU OFFLINE"
                    },
                    color = borderColor
                )
                if (shiz.rilDiscoveredCount > 0) {
                    BadgePill(
                        text = "${shiz.rilDiscoveredCount} RIL HITS",
                        color = RfColors.AccentCyan
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (shiz.state == ShizukuConnectionState.READY) {
                    Text(
                        text = if (showTechDiagnostics) "Hide NTN/RIL Log" else "NTN/RIL Log",
                        color = RfColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable { onToggleTechDiagnostics() }
                    )
                }
                if (shiz.rilDiscoveredCount > 0 && !shiz.rilScanActive) {
                    Text(
                        text = "Clear",
                        color = RfColors.AccentRose,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { onClearSweep() }
                    )
                }
            }
        }

        Text(
            text = "Unified MNO + Non-Terrestrial Network (NTN) Hardware Sweep",
            color = RfColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 13.5.sp
        )

        when (shiz.state) {
            ShizukuConnectionState.PERMISSION_REQUIRED -> {
                Text(
                    text = shiz.rilStatusMessage,
                    color = RfColors.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
                Button(
                    onClick = onAuthorize,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RfColors.AccentAmber,
                        contentColor = Color(0xFF1A1100)
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                    shape = RoundedCornerShape(9.dp)
                ) {
                    Text("Authorize Shizuku Access", fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                }
            }

            ShizukuConnectionState.BINDING_USER_SERVICE,
            ShizukuConnectionState.READY -> {
                LiveRadarAndStageVisualizer(
                    isSweeping = isActivelySweeping,
                    phaseIndex = shiz.rilPhaseIndex.coerceIn(1, shiz.rilPhaseTotal.coerceAtLeast(1)),
                    phaseTotal = shiz.rilPhaseTotal.coerceAtLeast(3),
                    elapsedSeconds = shiz.rilElapsedSeconds,
                    stageLabel = shiz.rilActiveStageLabel.ifBlank {
                        if (isActivelySweeping) "Initializing MediaTek RIL MNO + NTN Sweep..."
                        else "Idle — All MNO & 3GPP NTN bands ready"
                    },
                    totalCellsCount = state.allCells.size,
                    rilHitsCount = shiz.rilDiscoveredCount,
                    detectedGroups = detectedCarrierGroups
                )

                LiveCarrierCoverageStrip(
                    isSweeping = isActivelySweeping,
                    detectedGroups = detectedCarrierGroups
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!shiz.rilScanActive) {
                        Button(
                            onClick = onStartSweep,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = RfColors.AccentEmerald,
                                contentColor = Color(0xFF031A12)
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = "Sweep All MNO + NTN Bands",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.5.sp
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = onStopSweep,
                            border = BorderStroke(1.dp, RfColors.AccentRose.copy(alpha = 0.75f)),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = "Stop Hardware Sweep",
                                color = RfColors.AccentRose,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                        }
                    }

                    Text(
                        text = "Infrastructure Only (Zero MVNOs)",
                        color = RfColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }

                if (shiz.physicalChannels.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (pc in shiz.physicalChannels.take(6)) {
                            val bwMhz = SpectrumMath.formatMhz(pc.bandwidthKhz / 1000.0)
                            TelemetryKvChip(
                                key = "${pc.ratLabel}${pc.band?.let { " B$it" } ?: ""}",
                                value = "${bwMhz}MHz${pc.pci?.let { " PCI $it" } ?: ""}"
                            )
                        }
                    }
                }

                if (showTechDiagnostics) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF080D18))
                            .border(1.dp, RfColors.BorderSubtle, RoundedCornerShape(8.dp))
                            .padding(9.dp)
                    ) {
                        Text(
                            text = buildString {
                                appendLine(shiz.rilStatusMessage)
                                if (shiz.modemFiDiagnostics.isNotEmpty()) {
                                    append(shiz.modemFiDiagnostics)
                                }
                            }.trim(),
                            color = RfColors.AccentCyan,
                            fontSize = 10.5.sp,
                            lineHeight = 14.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            ShizukuConnectionState.NOT_RUNNING -> {
                Text(
                    text = shiz.rilStatusMessage,
                    color = RfColors.TextSecondary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveRadarAndStageVisualizer(
    isSweeping: Boolean,
    phaseIndex: Int,
    phaseTotal: Int,
    elapsedSeconds: Int,
    stageLabel: String,
    totalCellsCount: Int,
    rilHitsCount: Int,
    detectedGroups: Set<CarrierGroup>
) {
    val inf = rememberInfiniteTransition(label = "rfRadar")
    val radarAngleDeg by inf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "radarAngleDeg"
    )
    val pulseRadiusFrac by inf.animateFloat(
        initialValue = 0.18f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseRadiusFrac"
    )
    val shimmerFrac by inf.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1250, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmerFrac"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0xFF08111C))
            .border(
                width = 1.dp,
                color = if (isSweeping) RfColors.AccentEmerald.copy(alpha = 0.40f) else RfColors.BorderSubtle,
                shape = RoundedCornerShape(11.dp)
            )
            .padding(11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Canvas(modifier = Modifier.size(74.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = size.minDimension / 2f - 2.dp.toPx()
            val ringStroke = Stroke(width = 1.dp.toPx())
            val radarColor = if (isSweeping) RfColors.AccentEmerald else RfColors.AccentViolet

            drawCircle(color = Color(0xFF050B14), radius = radius, center = center)
            drawCircle(color = radarColor.copy(alpha = 0.20f), radius = radius * 0.35f, center = center, style = ringStroke)
            drawCircle(color = radarColor.copy(alpha = 0.25f), radius = radius * 0.68f, center = center, style = ringStroke)
            drawCircle(color = radarColor.copy(alpha = 0.50f), radius = radius, center = center, style = Stroke(width = 1.4.dp.toPx()))

            drawLine(
                color = radarColor.copy(alpha = 0.18f),
                start = Offset(center.x - radius, center.y),
                end = Offset(center.x + radius, center.y),
                strokeWidth = 1.dp.toPx()
            )
            drawLine(
                color = radarColor.copy(alpha = 0.18f),
                start = Offset(center.x, center.y - radius),
                end = Offset(center.x, center.y + radius),
                strokeWidth = 1.dp.toPx()
            )

            if (isSweeping) {
                drawCircle(
                    color = RfColors.AccentCyan.copy(alpha = (1f - pulseRadiusFrac) * 0.45f),
                    radius = radius * pulseRadiusFrac,
                    center = center,
                    style = Stroke(width = 1.5.dp.toPx())
                )
                drawArc(
                    color = RfColors.AccentEmerald.copy(alpha = 0.22f),
                    startAngle = radarAngleDeg - 64f,
                    sweepAngle = 64f,
                    useCenter = true,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f)
                )
                drawArc(
                    color = RfColors.AccentEmerald.copy(alpha = 0.42f),
                    startAngle = radarAngleDeg - 24f,
                    sweepAngle = 24f,
                    useCenter = true,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f)
                )
                val rad = Math.toRadians(radarAngleDeg.toDouble())
                val beamEnd = Offset(
                    x = center.x + (radius * cos(rad)).toFloat(),
                    y = center.y + (radius * sin(rad)).toFloat()
                )
                drawLine(
                    color = RfColors.AccentEmerald,
                    start = center,
                    end = beamEnd,
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            val blipAngles = listOf(
                CarrierGroup.TMOBILE to (35.0 to 0.52f),
                CarrierGroup.ATT to (145.0 to 0.58f),
                CarrierGroup.VERIZON to (230.0 to 0.55f),
                CarrierGroup.SPACEX_STARLINK to (300.0 to 0.84f),
                CarrierGroup.SKYLO to (80.0 to 0.84f),
                CarrierGroup.AST_SPACEMOBILE to (185.0 to 0.84f),
                CarrierGroup.ELVEO to (345.0 to 0.84f),
                CarrierGroup.GLOBALSTAR to (260.0 to 0.84f)
            )
            for ((grp, polar) in blipAngles) {
                if (grp in detectedGroups) {
                    val (deg, rFrac) = polar
                    val a = Math.toRadians(deg)
                    val pt = Offset(
                        x = center.x + (radius * rFrac * cos(a)).toFloat(),
                        y = center.y + (radius * rFrac * sin(a)).toFloat()
                    )
                    val c = RfColors.forCarrier(grp)
                    drawCircle(color = c.copy(alpha = 0.35f), radius = 5.5.dp.toPx(), center = pt)
                    drawCircle(color = c, radius = 3.dp.toPx(), center = pt)
                }
            }

            drawCircle(
                color = if (isSweeping) RfColors.AccentCyan else RfColors.TextSecondary,
                radius = 3.dp.toPx(),
                center = center
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isSweeping) {
                        "PHASE $phaseIndex OF $phaseTotal • ACTIVE"
                    } else {
                        "SWEEP STANDBY • READY"
                    },
                    color = if (isSweeping) RfColors.AccentEmerald else RfColors.AccentViolet,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "${formatElapsedMmSs(elapsedSeconds)} • $totalCellsCount cells",
                    color = RfColors.AccentCyan,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }

            Text(
                text = stageLabel,
                color = RfColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 15.5.sp
            )

            val deterministicProgress = if (isSweeping) {
                val withinStage = ((elapsedSeconds % 25) / 25f) * (1f / phaseTotal)
                (((phaseIndex - 1).toFloat() / phaseTotal) + withinStage).coerceIn(0.08f, 0.96f)
            } else if (rilHitsCount > 0 || elapsedSeconds > 0) {
                1f
            } else {
                0f
            }

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(7.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xFF142033))
            ) {
                val fillW = size.width * deterministicProgress
                if (fillW > 0f) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            colors = if (isSweeping) {
                                listOf(RfColors.AccentCyan, RfColors.AccentEmerald)
                            } else {
                                listOf(RfColors.AccentViolet, RfColors.AccentCyan)
                            }
                        ),
                        size = Size(fillW, size.height),
                        cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                    )
                }
                if (isSweeping) {
                    val glowW = size.width * 0.28f
                    val gx = (size.width + glowW) * shimmerFrac - glowW
                    val clampedStart = gx.coerceAtLeast(0f)
                    val clampedEnd = (gx + glowW).coerceAtMost(size.width)
                    if (clampedEnd > clampedStart) {
                        drawRoundRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.White.copy(alpha = 0.55f),
                                    Color.Transparent
                                ),
                                startX = gx,
                                endX = gx + glowW
                            ),
                            topLeft = Offset(clampedStart, 0f),
                            size = Size(clampedEnd - clampedStart, size.height),
                            cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PhaseStepBadge("1. EUTRAN + NGRAN", active = isSweeping && phaseIndex == 1, done = (!isSweeping && elapsedSeconds > 0) || phaseIndex > 1)
                PhaseStepBadge("2. EMTC_NTN B25", active = isSweeping && phaseIndex == 2, done = (!isSweeping && elapsedSeconds > 0) || phaseIndex > 2)
                PhaseStepBadge("3. NR_NTN / NB_IOT_NTN", active = isSweeping && phaseIndex >= 3, done = !isSweeping && elapsedSeconds > 0)
            }
        }
    }
}

@Composable
private fun PhaseStepBadge(text: String, active: Boolean, done: Boolean) {
    val color = when {
        active -> RfColors.AccentEmerald
        done -> RfColors.AccentCyan
        else -> Color(0xFF64748B)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(color.copy(alpha = if (active) 0.22f else 0.10f))
            .border(
                width = 1.dp,
                color = color.copy(alpha = if (active) 0.70f else 0.28f),
                shape = RoundedCornerShape(5.dp)
            )
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 9.5.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            fontFamily = FontFamily.Monospace
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveCarrierCoverageStrip(
    isSweeping: Boolean,
    detectedGroups: Set<CarrierGroup>
) {
    val watchedInfrastructure = listOf(
        "T-Mobile" to CarrierGroup.TMOBILE,
        "AT&T" to CarrierGroup.ATT,
        "Verizon" to CarrierGroup.VERIZON,
        "Starlink" to CarrierGroup.SPACEX_STARLINK,
        "Skylo" to CarrierGroup.SKYLO,
        "AST" to CarrierGroup.AST_SPACEMOBILE,
        "Elveo" to CarrierGroup.ELVEO
    )

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for ((label, grp) in watchedInfrastructure) {
            val found = grp in detectedGroups
            val c = if (found) RfColors.forCarrier(grp) else Color(0xFF64748B)
            val statusSuffix = when {
                found -> "✓"
                isSweeping -> "…"
                else -> "—"
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(c.copy(alpha = if (found) 0.18f else 0.08f))
                    .border(
                        width = 1.dp,
                        color = c.copy(alpha = if (found) 0.60f else 0.25f),
                        shape = RoundedCornerShape(7.dp)
                    )
                    .padding(horizontal = 8.dp, vertical = 3.5.dp)
            ) {
                Text(
                    text = "$label $statusSuffix",
                    color = if (found) c else RfColors.TextSecondary,
                    fontSize = 10.5.sp,
                    fontWeight = if (found) FontWeight.Bold else FontWeight.Normal,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun SecurityAndCacheStrip(
    state: PureRfUiState,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onClearCache: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0B1422))
            .border(1.dp, Color(0xFF1D3557), RoundedCornerShape(12.dp))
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
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BadgePill(
                    text = if (!state.securityAudit.hasInternetPermission) "ZERO INTERNET" else "WARN: NET",
                    color = if (!state.securityAudit.hasInternetPermission) RfColors.AccentEmerald else RfColors.AccentRose
                )
                BadgePill(text = "INFRA + AOSP NTN", color = RfColors.AccentTeal)
                BadgePill(
                    text = "RF CACHE: ${state.cacheEntries.size} CH",
                    color = RfColors.AccentViolet
                )
            }
            Text(
                text = if (expanded) "Hide" else "Audit",
                color = RfColors.TextSecondary,
                fontSize = 11.sp
            )
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Security Audit: [${state.securityAudit.requestedPermissions.joinToString()}] — ZERO INTERNET permission & ZERO GPS calls.\nInfrastructure-Only Policy: MVNOs & virtual PLMNs (FirstNet 313-100 -> AT&T, Google Fi 310-240 -> T-Mobile, Boost 313-340 -> AT&T, Xfinity/Visible -> Verizon) map strictly to the physical RAN owner.\nAndroid AOSP NTN Constellations: SpaceX Starlink (310-830/901-08, EMTC_NTN B25 & NR_NTN n70), Skylo (901-98, NB_IOT_NTN B255/B23), AST SpaceMobile (901-57 & AT&T/VZW B5 SCS), Elveo Mobile (314-590/901-10, n256 S-band), Globalstar (901-01, PROPRIETARY / B53).",
                color = RfColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
            if (state.cacheEntries.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Cross-SIM & Session Learned Channels:",
                        color = RfColors.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Clear Cache",
                        color = RfColors.AccentRose,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { onClearCache() }
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                for (entry in state.cacheEntries) {
                    Text(
                        text = "• ${entry.rat.label} ARFCN ${entry.arfcn} -> ${entry.carrierName} (${entry.plmn}) via SIM ${entry.sourceSlotIndex + 1} [${entry.sourceKind}]",
                        color = RfColors.AccentCyan,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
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
            .background(RfColors.BgCardElevated)
            .border(1.dp, RfColors.AccentCyan.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(16.dp)
    ) {
        Text(
            text = "Baseband Telemetry Access Required",
            color = RfColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Android gates TelephonyManager.getAllCellInfo() and Dual-SIM SubscriptionManager behind Fine Location & Phone State permissions because cell IDs exist in radio frames. Pure-RF Scanner never requests GPS coordinates, holds zero INTERNET permission, and performs 100% on-device 3GPP spectrum math.",
            color = RfColors.TextSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onGrant,
                colors = ButtonDefaults.buttonColors(
                    containerColor = RfColors.AccentCyan,
                    contentColor = Color(0xFF04131D)
                )
            ) {
                Text("Grant Radio Access", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(onClick = onTryDemo) {
                Text("Preview Demo RF", color = RfColors.AccentAmber)
            }
        }
    }
}

@Composable
private fun WarningsBanner(warnings: List<String>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF231B0C))
            .border(1.dp, RfColors.AccentAmber.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (w in warnings) {
            Text(
                text = w,
                color = Color(0xFFFDE68A),
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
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
private fun ScanModeReadinessCard(
    assessment: ScanModeAssessment,
    onOpenNetworkSettings: (Int?) -> Unit
) {
    val accent = if (assessment.readiness.isOptimal) RfColors.AccentEmerald else RfColors.AccentAmber
    val bg = if (assessment.readiness.isOptimal) Color(0xFF0A1F1A) else Color(0xFF221A0B)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BadgePill(
                text = assessment.readiness.badgeText,
                color = accent
            )
            Text(
                text = "Network Select ↗",
                color = accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onOpenNetworkSettings(assessment.recommendedSubIdForSettings) }
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = assessment.headline,
            color = RfColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 13.5.sp
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = assessment.detail,
            color = RfColors.TextSecondary,
            fontSize = 11.5.sp,
            lineHeight = 16.sp
        )
    }
}

@Composable
private fun DualSimOverviewRow(
    subscriptions: List<SimSubscriptionSnapshot>,
    onOpenSimSettings: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (sub in subscriptions) {
            val modeColor = when (sub.selectionState) {
                NetworkSelectionState.MANUAL -> RfColors.AccentEmerald
                NetworkSelectionState.AUTO -> RfColors.AccentAmber
                NetworkSelectionState.UNKNOWN -> RfColors.TextSecondary
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(RfColors.BgCard)
                    .border(1.dp, RfColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .clickable { onOpenSimSettings(sub.subscriptionId) }
                    .padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BadgePill(
                        text = "SIM ${sub.simSlotIndex + 1}",
                        color = if (sub.simSlotIndex == 0) RfColors.AccentCyan else RfColors.AccentEmerald
                    )
                    Text(
                        text = sub.dataRatLabel,
                        color = RfColors.TextSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = sub.networkOperatorName,
                    color = RfColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "RAN ${sub.networkPlmn ?: "—"} • SIM ${sub.simPlmn ?: "—"} • NTN=${sub.isUsingNonTerrestrialNetwork}",
                    color = RfColors.TextSecondary,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(modifier = Modifier.height(6.dp))
                BadgePill(
                    text = sub.selectionState.shortLabel,
                    color = modeColor
                )
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = "${sub.servingCount} serving • ${sub.neighborCount} neighbors",
                    color = RfColors.AccentCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TierBreakdownAndFilters(
    state: PureRfUiState,
    visibleCount: Int,
    onSimFilter: (SimFilter) -> Unit,
    onRoleFilter: (RoleFilter) -> Unit,
    onRatFilter: (RatType?) -> Unit,
    onTierFilter: (InferenceTier?) -> Unit,
    onToggleDedup: () -> Unit
) {
    val tierCounts = remember(state.allCells) {
        state.allCells.groupingBy { it.inference.tier }.eachCount()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(RfColors.BgCard)
            .border(1.dp, RfColors.BorderSubtle, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Detected Infrastructure Antennae ($visibleCount / ${state.allCells.size})",
                color = RfColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
            Text(
                text = if (state.deduplicateCrossSimTwins) "Dedup Twins: ON" else "Per-SIM View",
                color = RfColors.AccentCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onToggleDedup() }
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val tiers = listOf(
                InferenceTier.BROADCAST_PLMN,
                InferenceTier.CROSS_SIM_CACHE,
                InferenceTier.SPECTRUM_EXCLUSIVE,
                InferenceTier.RF_HEURISTIC_LOCK,
                InferenceTier.SHARED_CANDIDATES
            )
            for (tier in tiers) {
                val count = tierCounts[tier] ?: 0
                val selected = state.tierFilter == tier
                val color = RfColors.forTier(tier)
                FilterChip(
                    selected = selected,
                    onClick = { onTierFilter(tier) },
                    label = {
                        Text(
                            text = "${tier.shortBadge} ($count)",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = color.copy(alpha = 0.22f),
                        selectedLabelColor = color
                    )
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SmallFilterChip("All SIMs", state.simFilter == SimFilter.ALL) { onSimFilter(SimFilter.ALL) }
            if (state.subscriptions.size > 1) {
                SmallFilterChip("SIM 1", state.simFilter == SimFilter.SIM_1) { onSimFilter(SimFilter.SIM_1) }
                SmallFilterChip("SIM 2", state.simFilter == SimFilter.SIM_2) { onSimFilter(SimFilter.SIM_2) }
            }
            SmallFilterChip("Serving", state.roleFilter == RoleFilter.SERVING) {
                onRoleFilter(if (state.roleFilter == RoleFilter.SERVING) RoleFilter.ALL else RoleFilter.SERVING)
            }
            SmallFilterChip("Neighbors", state.roleFilter == RoleFilter.NEIGHBORS) {
                onRoleFilter(if (state.roleFilter == RoleFilter.NEIGHBORS) RoleFilter.ALL else RoleFilter.NEIGHBORS)
            }
            SmallFilterChip("5G NR", state.ratFilter == RatType.NR) { onRatFilter(RatType.NR) }
            SmallFilterChip("LTE", state.ratFilter == RatType.LTE) { onRatFilter(RatType.LTE) }
        }
    }
}

@Composable
private fun SmallFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(text = label, fontSize = 11.sp) }
    )
}

@Composable
private fun MnoGroupHeader(
    group: MnoAntennaGroup,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val carrierColor = RfColors.forCarrier(group.carrierGroup)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0E1729))
            .border(
                width = if (group.isConnected) 1.4.dp else 1.1.dp,
                color = if (group.isConnected) carrierColor.copy(alpha = 0.70f) else RfColors.BorderSubtle,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onToggleExpand() }
            .padding(horizontal = 13.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(carrierColor)
            )
            Text(
                text = group.displayName,
                color = carrierColor,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 15.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (group.isConnected) {
                BadgePill(text = "CONNECTED", color = RfColors.AccentEmerald)
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "${group.cells.size} ${if (group.cells.size == 1) "tower" else "towers"}",
                color = RfColors.TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
            group.headerDbm?.let { dbm ->
                Text(
                    text = "$dbm dBm",
                    color = RfColors.forDbm(dbm),
                    fontSize = 12.sp,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AntennaTelemetryCard(
    cell: ResolvedAntennaCell,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val raw = cell.raw
    val inf = cell.inference
    val carrierColor = RfColors.forCarrier(inf.primaryGroup)
    val tierColor = RfColors.forTier(inf.tier)
    val isServing = raw.connectionRole != ConnectionRole.NEIGHBOR || raw.isRegistered
    val spec = inf.spectrum
    val bandLabel = spec?.bandLabel
        ?: if (raw.isFromShizukuRilScan) "PLMN" else "—"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (isServing) RfColors.BgCardElevated else RfColors.BgCard)
            .border(
                width = if (isServing) 1.2.dp else 1.dp,
                color = if (isServing) carrierColor.copy(alpha = 0.60f) else RfColors.BorderSubtle,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable { onToggleExpand() }
            .padding(horizontal = 11.dp, vertical = 9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (isServing) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(RfColors.AccentEmerald)
                    )
                }
                Text(
                    text = raw.rat.label,
                    color = RfColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                BadgePill(
                    text = bandLabel,
                    color = carrierColor
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SignalBarsIndicator(level = raw.signalLevel, color = RfColors.forDbm(raw.primaryDbm))
                Text(
                    text = raw.primaryDbm?.let { "$it dBm" } ?: "PLMN Hit",
                    color = RfColors.forDbm(raw.primaryDbm),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Text(
                    text = if (expanded) "▴" else "▾",
                    color = RfColors.TextSecondary,
                    fontSize = 12.sp
                )
            }
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    BadgePill(
                        text = if (cell.alsoSeenOnSlots.size > 1) "SIM 1+2" else "SIM ${raw.simSlotIndex + 1}",
                        color = if (raw.simSlotIndex == 0) RfColors.AccentCyan else RfColors.AccentEmerald
                    )
                    BadgePill(
                        text = raw.connectionRole.label,
                        color = if (isServing) RfColors.AccentEmerald else RfColors.TextSecondary
                    )
                    if (raw.isFromShizukuRilScan) {
                        BadgePill(
                            text = "SHIZUKU RIL",
                            color = RfColors.AccentViolet
                        )
                    }
                    if (raw.isNtnSatellite) {
                        BadgePill(
                            text = raw.ntRadioTechnology?.constantName ?: "NT_RADIO_TECHNOLOGY_UNKNOWN",
                            color = RfColors.AccentTeal
                        )
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                BadgePill(text = inf.tier.shortBadge, color = tierColor)
            }

            Spacer(modifier = Modifier.height(8.dp))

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
                        fontSize = 14.sp
                    )
                    if (spec != null) {
                        Text(
                            text = spec.subBlockLabel,
                            color = RfColors.TextPrimary,
                            fontSize = 11.5.sp
                        )
                    } else if (raw.arfcn == null && raw.isFromShizukuRilScan) {
                        Text(
                            text = "Unmasked via Hardware PLMN Sweep",
                            color = RfColors.TextPrimary,
                            fontSize = 11.5.sp
                        )
                    }
                }
                val qualityLine = buildList {
                    raw.rsrqDb?.let { add("RSRQ $it dB") }
                    raw.sinrDb?.let { add("SINR $it dB") }
                }.joinToString(" • ")
                if (qualityLine.isNotEmpty()) {
                    Text(
                        text = qualityLine,
                        color = RfColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(9.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                inf.spectrum?.downlinkMhz?.let { mhz ->
                    TelemetryKvChip("DL", "${SpectrumMath.formatMhz(mhz)} MHz")
                }
                raw.arfcn?.let { ch ->
                    val chName = when (raw.rat) {
                        RatType.NR -> "NR-ARFCN"
                        RatType.LTE -> "EARFCN"
                        RatType.WCDMA -> "UARFCN"
                        RatType.GSM -> "ARFCN"
                    }
                    TelemetryKvChip(chName, ch.toString())
                }
                raw.pciOrCode?.let { code ->
                    val label = when (raw.rat) {
                        RatType.NR, RatType.LTE -> "PCI"
                        RatType.WCDMA -> "PSC"
                        RatType.GSM -> "BSIC"
                    }
                    TelemetryKvChip(label, code.toString())
                }
                raw.bandwidthKhz?.let { khz ->
                    val bwMhz = SpectrumMath.formatMhz(khz / 1000.0)
                    TelemetryKvChip("BW", "$bwMhz MHz")
                }
                raw.tacOrLac?.let { tac ->
                    val label = if (raw.rat == RatType.NR || raw.rat == RatType.LTE) "TAC" else "LAC"
                    TelemetryKvChip(label, tac.toString())
                }
                raw.cellIdentityLong?.let { cid ->
                    if (raw.rat == RatType.LTE) {
                        val enb = cid shr 8
                        val sector = cid and 0xFF
                        TelemetryKvChip("eNB:Sec", "$enb:$sector")
                    } else if (raw.rat == RatType.NR) {
                        TelemetryKvChip("NCI", cid.toString())
                    } else {
                        TelemetryKvChip("CID", cid.toString())
                    }
                }
                raw.primaryPlmn?.let { plmn ->
                    TelemetryKvChip("SIB1 PLMN", plmn)
                }
                if (inf.mocnPlmns.isNotEmpty()) {
                    TelemetryKvChip("Extra PLMNs", inf.mocnPlmns.joinToString(","))
                }
                if (raw.isNtnSatellite) {
                    TelemetryKvChip("isUsingNonTerrestrialNetwork", raw.serviceStateNtnActive.toString())
                    TelemetryKvChip("NtnSignalStrength", raw.ntnSignalStrengthLevel.constantName)
                }
                raw.timingAdvance?.let { ta ->
                    val estMeters = (ta * 78.12).toInt()
                    TelemetryKvChip("TA", "$ta (~${estMeters}m RF)")
                }
                raw.cqi?.let { TelemetryKvChip("CQI", it.toString()) }
                raw.csiSinrDb?.let { TelemetryKvChip("CSI-SINR", "$it dB") }
            }

            Spacer(modifier = Modifier.height(9.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF0A111D))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Text(
                    text = inf.reasoning,
                    color = RfColors.TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }
    }
}

@Composable
private fun BadgePill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.42f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.5.dp)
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
private fun TelemetryKvChip(key: String, value: String) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF0B1320))
            .border(1.dp, RfColors.BorderSubtle, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$key ",
            color = RfColors.TextSecondary,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = value,
            color = RfColors.TextPrimary,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun SignalBarsIndicator(level: Int, color: Color) {
    val clamped = level.coerceIn(0, 4)
    Canvas(modifier = Modifier.size(width = 18.dp, height = 14.dp)) {
        val barCount = 4
        val gap = 2.dp.toPx()
        val barWidth = (size.width - gap * (barCount - 1)) / barCount
        for (i in 0 until barCount) {
            val frac = (i + 1) / barCount.toFloat()
            val barHeight = size.height * (0.28f + 0.72f * frac)
            val active = (i + 1) <= clamped
            drawRoundRect(
                color = if (active) color else Color(0xFF283548),
                topLeft = Offset(x = i * (barWidth + gap), y = size.height - barHeight),
                size = Size(width = barWidth, height = barHeight),
                cornerRadius = CornerRadius(2f, 2f)
            )
        }
    }
}
