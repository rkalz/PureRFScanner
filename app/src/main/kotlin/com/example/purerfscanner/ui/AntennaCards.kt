package com.example.purerfscanner.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.ServingRadioMode
import com.example.purerfscanner.rf.SpectrumMath

@Composable
internal fun MnoHeaderRow(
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
            .clickable(onClick = onToggleExpand)
            .padding(end = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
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
internal fun AntennaTelemetryRow(
    cell: ResolvedAntennaCell,
    isPrimary: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val raw = cell.raw
    val inf = cell.inference
    val carrierColor = RfColors.forCarrier(inf.primaryGroup)
    val isServing = raw.isServingOrRegistered
    val spec = inf.spectrum
    val bandLabel = spec?.bandLabel ?: if (raw.isFromShizukuRilScan) "PLMN" else "—"
    val baseRatLabel = SpectrumMath.carrierRatLabel(
        rat = raw.rat,
        carrierGroup = inf.primaryGroup,
        bandNumber = spec?.bandNumber,
        downlinkMhz = spec?.downlinkMhz
    )
    // Match status-bar branding on serving bars (e.g. "5G" / "5GUC" / "5G+" / "5GUW" / "5GE")
    // while expanded details specify the underlying radio mode (5G SA, 5G NSA, or LTE*).
    val ratDisplayLabel = when {
        isServing && raw.rat == RatType.LTE && !raw.servingBrandingLabel.isNullOrBlank() -> raw.servingBrandingLabel
        isPrimary && !raw.servingBrandingLabel.isNullOrBlank() -> raw.servingBrandingLabel
        else -> baseRatLabel
    }
    val bandTier = SpectrumMath.bandTierLabel(spec?.bandNumber, spec?.downlinkMhz)
    val bandTierColor = when (bandTier) {
        "Low" -> RfColors.AccentTeal
        "Mid" -> RfColors.AccentSky
        "mmWave" -> RfColors.AccentAmber
        else -> RfColors.TextSecondary
    }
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
            .clickable(onClick = onToggleExpand)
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
                    ServingCellRoleIcon(isPrimary = isPrimary)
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

            val telemetryRows = buildTelemetryRows(cell)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (pair in telemetryRows.chunked(2)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TelemetryGridCell(pair[0].first, pair[0].second, Modifier.weight(1f))
                        if (pair.size > 1) {
                            TelemetryGridCell(pair[1].first, pair[1].second, Modifier.weight(1f))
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
            val modeCallout = when {
                raw.servingRadioMode == ServingRadioMode.LTE_STAR || raw.has5gUliWithoutNr ->
                    "LTE*: Status bar shows $ratDisplayLabel branding via SIB2 upperLayerIndication, with no connected 5G NR carrier."
                raw.servingRadioMode == ServingRadioMode.NR_NSA && raw.rat == RatType.LTE ->
                    "5G NSA: Non-standalone EN-DC connection anchored on this LTE carrier with active 5G NR data."
                else -> null
            }
            if (modeCallout != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = modeCallout,
                    color = RfColors.AccentSky,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }
    }
}

@Composable
internal fun ServingCellRoleIcon(
    isPrimary: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(10.dp)) {
        val center = Offset(size.width * 0.5f, size.height * 0.5f)
        if (isPrimary) {
            drawDiamond(center = center, radiusPx = 4.5.dp.toPx(), color = RfColors.AccentMint)
        } else {
            drawCircle(
                color = RfColors.AccentMint,
                radius = 3.6.dp.toPx(),
                center = center
            )
        }
    }
}
