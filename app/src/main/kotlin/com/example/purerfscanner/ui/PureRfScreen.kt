package com.example.purerfscanner.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.service.RfSweepForegroundService

@Composable
fun PureRfScreen(viewModel: PureRfViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showTechDiagnostics by remember { mutableStateOf(false) }
    var expandedCellKeys by remember { mutableStateOf(setOf<String>()) }
    var expandedMnoGroups by remember { mutableStateOf(setOf<CarrierGroup>()) }
    var askedNotifPermThisSession by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionsResult()
    }
    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(state.hasPermissions) {
        if (state.hasPermissions &&
            !askedNotifPermThisSession &&
            Build.VERSION.SDK_INT >= 33 &&
            !RfSweepForegroundService.canPostNotifications(context)
        ) {
            askedNotifPermThisSession = true
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val filteredCells = remember(
        state.allCells,
        state.simFilter,
        state.roleFilter,
        state.ratFilter,
        state.tierFilter,
        state.deduplicateCrossSimTwins
    ) {
        filterAntennaCells(
            allCells = state.allCells,
            simFilter = state.simFilter,
            roleFilter = state.roleFilter,
            ratFilter = state.ratFilter,
            tierFilter = state.tierFilter,
            deduplicateCrossSimTwins = state.deduplicateCrossSimTwins
        )
    }

    val groupedMnoCells = remember(filteredCells, state.subscriptions) {
        groupAndSortAntennae(cells = filteredCells, subscriptions = state.subscriptions)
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
                    onScanNow = viewModel::triggerManualScan,
                    onStopSweep = viewModel::stopShizukuRilSweep,
                    onClearSweep = viewModel::clearShizukuRilSweep,
                    onAuthorize = viewModel::authorizeShizuku,
                    onToggleContinuous = viewModel::toggleContinuousScan
                )
            }

            if (!state.hasPermissions) {
                item {
                    PermissionPromptCard(
                        onGrant = {
                            val perms = buildList {
                                add(Manifest.permission.ACCESS_FINE_LOCATION)
                                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                                add(Manifest.permission.READ_PHONE_STATE)
                                if (Build.VERSION.SDK_INT >= 33) {
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }.toTypedArray()
                            permLauncher.launch(perms)
                        }
                    )
                }
            }

            if (state.warnings.isNotEmpty()) {
                item { WarningsStrip(warnings = state.warnings) }
            }

            if (state.subscriptions.isNotEmpty()) {
                if (!state.scanModeAssessment.readiness.isOptimal) {
                    item {
                        ScanModeReadinessStrip(
                            assessment = state.scanModeAssessment,
                            onOpenNetworkSettings = { subId -> openOperatorSelectionSettings(context, subId) }
                        )
                    }
                }
                item {
                    DualSimSplitRow(
                        subscriptions = state.subscriptions,
                        onOpenSimSettings = { subId -> openOperatorSelectionSettings(context, subId) }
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

            item { Spacer(modifier = Modifier.height(28.dp)) }
        }
    }
}
