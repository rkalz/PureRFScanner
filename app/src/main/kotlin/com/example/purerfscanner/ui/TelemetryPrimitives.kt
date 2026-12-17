package com.example.purerfscanner.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.ServingRadioMode
import com.example.purerfscanner.rf.PlmnRegistry
import com.example.purerfscanner.rf.SpectrumMath

internal fun buildTelemetryRows(cell: ResolvedAntennaCell): List<Pair<String, String>> = buildList {
    val raw = cell.raw
    val inf = cell.inference
    val simTag = if (cell.alsoSeenOnSlots.size > 1) "SIM 1+2" else "SIM ${raw.simSlotIndex + 1}"
    add("SIM / Role" to "$simTag · ${raw.connectionRole.label}")
    val radioModeText = if (raw.isServingOrRegistered) {
        when (raw.servingRadioMode) {
            ServingRadioMode.NR_SA ->
                if (raw.connectionRole == ConnectionRole.PRIMARY_SERVING) "5G SA" else "5G SA (NR-CA)"
            ServingRadioMode.NR_NSA ->
                if (raw.rat == RatType.LTE) "5G NSA (LTE Anchor)" else "5G NSA (NR Carrier)"
            ServingRadioMode.LTE_STAR -> "LTE* (5G ULI · No NR)"
            ServingRadioMode.LTE_5GE -> "LTE (5GE Branding)"
            ServingRadioMode.LTE_CA -> "LTE-CA"
            ServingRadioMode.LTE -> "LTE"
            ServingRadioMode.LEGACY -> raw.rat.label
            ServingRadioMode.IDLE, null -> when {
                raw.has5gUliWithoutNr -> "LTE* (5G ULI · No NR)"
                raw.rat == RatType.NR -> "5G SA"
                else -> raw.rat.label
            }
        }
    } else {
        raw.rat.label
    }
    add("Radio Mode" to radioModeText)
    inf.spectrum?.downlinkMhz?.let { add("Downlink" to "${SpectrumMath.formatMhz(it)} MHz") }
    raw.arfcn?.let { add(raw.rat.channelLabel to it.toString()) }
    raw.pciOrCode?.let { add(raw.rat.codeLabel to it.toString()) }
    raw.bandwidthKhz?.let { add("Bandwidth" to "${SpectrumMath.formatMhz(it / 1000.0)} MHz") }
    raw.tacOrLac?.let { add(raw.rat.areaLabel to it.toString()) }
    raw.cellIdentityLong?.let { cid ->
        when (raw.rat) {
            RatType.LTE -> add("eNB : Sec" to "${cid shr 8}:${cid and 0xFF}")
            RatType.NR -> add("NCI" to cid.toString())
            else -> add("Cell ID" to cid.toString())
        }
    }
    raw.primaryPlmn?.let { add("SIB1 PLMN" to PlmnRegistry.formatWithOwner(it, raw.operatorAlpha)) }
    if (inf.mocnPlmns.isNotEmpty()) {
        add("Extra PLMNs" to inf.mocnPlmns.joinToString(", ") { PlmnRegistry.formatWithOwner(it) })
    }
    if (raw.rsrqDb != null || raw.sinrDb != null) {
        val quality = when {
            raw.rsrqDb != null && raw.sinrDb != null -> "RSRQ ${raw.rsrqDb} · SINR ${raw.sinrDb} dB"
            raw.rsrqDb != null -> "RSRQ ${raw.rsrqDb} dB"
            else -> "SINR ${raw.sinrDb} dB"
        }
        add("Quality" to quality)
    }
    raw.timingAdvance?.let { ta ->
        add("Timing Adv" to "$ta (~${(ta * 78.12).toInt()}m)")
    }
    if (raw.isNtnSatellite) {
        add("NTN Tech" to (raw.ntRadioTechnology?.displayLabel ?: "Unknown NTN"))
        add("NTN Signal" to raw.ntnSignalStrengthLevel.displayLabel)
    }
}

@Composable
internal fun TelemetryGridCell(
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
            lineHeight = 14.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun TagChip(text: String, color: Color) {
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
internal fun LinearSignalMeter(dbm: Int?, color: Color) {
    val fillFrac = if (dbm == null) 0.15f else ((dbm + 130f) / 70f).coerceIn(0.08f, 1f)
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
