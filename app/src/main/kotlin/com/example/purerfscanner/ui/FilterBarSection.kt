package com.example.purerfscanner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.RatType

@Composable
internal fun FilterAndSummaryBar(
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
            if (state.subscriptions.size > 1) {
                Text(
                    text = if (state.deduplicateCrossSimTwins) "Dedup: ON" else "Per-SIM",
                    color = RfColors.AccentSky,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onToggleDedup)
                )
            }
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
            if (RatType.NR in state.allowedRats) {
                InstrumentFilterPill("5G NR", state.ratFilter == RatType.NR) { onRatFilter(RatType.NR) }
            }
            if (RatType.LTE in state.allowedRats) {
                InstrumentFilterPill("LTE", state.ratFilter == RatType.LTE) { onRatFilter(RatType.LTE) }
            }

            for (tier in InferenceTier.entries.filter { it.showInQuickFilter }) {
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
            .clickable(onClick = onClick)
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
