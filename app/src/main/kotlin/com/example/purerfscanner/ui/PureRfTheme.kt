package com.example.purerfscanner.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.InferenceTier

object RfColors {
    val BgDeep = Color(0xFF070B12)
    val BgCard = Color(0xFF101826)
    val BgCardElevated = Color(0xFF162133)
    val BorderSubtle = Color(0xFF23324B)
    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val AccentCyan = Color(0xFF38BDF8)
    val AccentEmerald = Color(0xFF34D399)
    val AccentAmber = Color(0xFFFBBF24)
    val AccentViolet = Color(0xFFA78BFA)
    val AccentTeal = Color(0xFF2DD4BF)
    val AccentRose = Color(0xFFFB7185)

    fun forCarrier(group: CarrierGroup): Color = when (group) {
        CarrierGroup.VERIZON -> Color(0xFFF87171)
        CarrierGroup.ATT -> Color(0xFF38BDF8)
        CarrierGroup.TMOBILE -> Color(0xFFF472B6)
        CarrierGroup.SPACEX_STARLINK -> Color(0xFFC084FC)
        CarrierGroup.SKYLO -> Color(0xFF2DD4BF)
        CarrierGroup.AST_SPACEMOBILE -> Color(0xFF60A5FA)
        CarrierGroup.ELVEO -> Color(0xFFFBBF24)
        CarrierGroup.GLOBALSTAR -> Color(0xFFFB923C)
        CarrierGroup.GRAIN_DIVESTED -> Color(0xFF94A3B8)
        CarrierGroup.CBRS_SHARED -> Color(0xFFA78BFA)
        CarrierGroup.MULTIPLE -> Color(0xFFFBBF24)
        CarrierGroup.OTHER -> Color(0xFF93C5FD)
        CarrierGroup.UNKNOWN -> Color(0xFF64748B)
    }

    fun forTier(tier: InferenceTier): Color = when (tier) {
        InferenceTier.BROADCAST_PLMN -> AccentEmerald
        InferenceTier.CROSS_SIM_CACHE -> AccentCyan
        InferenceTier.SPECTRUM_EXCLUSIVE -> AccentViolet
        InferenceTier.RF_HEURISTIC_LOCK -> AccentTeal
        InferenceTier.SHARED_CANDIDATES -> AccentAmber
        InferenceTier.UNRESOLVED_RF -> Color(0xFF64748B)
    }

    fun forDbm(dbm: Int?): Color = when {
        dbm == null -> Color(0xFF64748B)
        dbm >= -85 -> AccentEmerald
        dbm >= -100 -> AccentCyan
        dbm >= -112 -> AccentAmber
        else -> AccentRose
    }
}

private val PureRfDarkScheme = darkColorScheme(
    primary = RfColors.AccentCyan,
    secondary = RfColors.AccentEmerald,
    tertiary = RfColors.AccentViolet,
    background = RfColors.BgDeep,
    surface = RfColors.BgCard,
    surfaceVariant = RfColors.BgCardElevated,
    onPrimary = Color(0xFF04131D),
    onBackground = RfColors.TextPrimary,
    onSurface = RfColors.TextPrimary,
    onSurfaceVariant = RfColors.TextSecondary,
    outline = RfColors.BorderSubtle
)

@Composable
fun PureRfTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PureRfDarkScheme,
        content = content
    )
}
