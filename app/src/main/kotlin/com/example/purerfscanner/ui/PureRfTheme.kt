package com.example.purerfscanner.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.InferenceTier

object RfColors {
    // Matte Obsidian / Graphite Field Instrument Palette
    val BgDeep = Color(0xFF0B0C0E)
    val BgSurface = Color(0xFF131519)
    val BgElevated = Color(0xFF1A1D23)
    val BgSubtle = Color(0xFF0F1013)
    val BorderHairline = Color(0xFF262930)
    val BorderStrong = Color(0xFF353942)

    val TextPrimary = Color(0xFFF2F2F0)
    val TextSecondary = Color(0xFF8B909A)
    val TextMuted = Color(0xFF5D626C)

    val AccentMint = Color(0xFF22C55E)
    val AccentScell = Color(0xFF34D399)
    val AccentSky = Color(0xFF38BDF8)
    val AccentAmber = Color(0xFFF59E0B)
    val AccentCoral = Color(0xFFF43F5E)
    val AccentViolet = Color(0xFFA855F7)
    val AccentTeal = Color(0xFF14B8A6)

    fun forCarrier(group: CarrierGroup): Color = when (group) {
        CarrierGroup.VERIZON -> Color(0xFFEF4444)
        CarrierGroup.ATT -> Color(0xFF38BDF8)
        CarrierGroup.TMOBILE -> Color(0xFFEC4899)
        CarrierGroup.STARLINK -> Color(0xFFA855F7)
        CarrierGroup.SKYLO -> Color(0xFF14B8A6)
        CarrierGroup.AST_SPACEMOBILE -> Color(0xFF3B82F6)
        CarrierGroup.ELVEO -> Color(0xFFF59E0B)
        CarrierGroup.GLOBALSTAR -> Color(0xFFF97316)
        CarrierGroup.GRAIN_DIVESTED -> Color(0xFF8B909A)
        CarrierGroup.CBRS_SHARED -> Color(0xFF8B5CF6)
        CarrierGroup.MULTIPLE -> Color(0xFFF59E0B)
        CarrierGroup.OTHER -> Color(0xFF60A5FA)
        CarrierGroup.UNKNOWN -> Color(0xFF6B7280)
    }

    fun forTier(tier: InferenceTier): Color = when (tier) {
        InferenceTier.BROADCAST_PLMN -> AccentMint
        InferenceTier.CROSS_SIM_CACHE -> AccentSky
        InferenceTier.SPECTRUM_EXCLUSIVE -> AccentViolet
        InferenceTier.RF_HEURISTIC_LOCK -> AccentTeal
        InferenceTier.SHARED_CANDIDATES -> AccentAmber
        InferenceTier.UNRESOLVED_RF -> TextMuted
    }

    fun forDbm(dbm: Int?): Color = when {
        dbm == null -> TextMuted
        dbm >= -85 -> AccentMint
        dbm >= -100 -> AccentSky
        dbm >= -112 -> AccentAmber
        else -> AccentCoral
    }
}

private val PureRfInstrumentScheme = darkColorScheme(
    primary = RfColors.AccentSky,
    secondary = RfColors.AccentMint,
    tertiary = RfColors.AccentViolet,
    background = RfColors.BgDeep,
    surface = RfColors.BgSurface,
    surfaceVariant = RfColors.BgElevated,
    onPrimary = Color(0xFF061018),
    onBackground = RfColors.TextPrimary,
    onSurface = RfColors.TextPrimary,
    onSurfaceVariant = RfColors.TextSecondary,
    outline = RfColors.BorderHairline
)

@Composable
fun PureRfTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PureRfInstrumentScheme,
        content = content
    )
}
