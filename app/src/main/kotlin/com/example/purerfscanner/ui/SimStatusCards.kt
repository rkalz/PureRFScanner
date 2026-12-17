package com.example.purerfscanner.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.ScanModeAssessment
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.PlmnRegistry

@Composable
internal fun PermissionPromptCard(onGrant: () -> Unit) {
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
            text = "Location and Phone State permissions are required for Android cell APIs. Pure-RF never queries GPS and has no internet permission.",
            color = RfColors.TextSecondary,
            fontSize = 12.5.sp,
            lineHeight = 17.sp
        )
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
    }
}

@Composable
internal fun WarningsStrip(warnings: List<String>) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(RfColors.AccentAmber.copy(alpha = 0.10f))
            .border(1.dp, RfColors.AccentAmber.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for (warning in warnings) {
                Text(
                    text = warning,
                    color = Color(0xFFFDE68A),
                    fontSize = 11.5.sp,
                    lineHeight = 15.5.sp
                )
            }
        }
    }
}

@Composable
internal fun ScanModeReadinessStrip(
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
internal fun DualSimSplitRow(
    subscriptions: List<SimSubscriptionSnapshot>,
    onOpenSimSettings: (Int) -> Unit
) {
    val isDual = subscriptions.size > 1
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (sub in subscriptions) {
            val simColor = if (sub.simSlotIndex == 0) RfColors.AccentSky else RfColors.AccentMint
            val modeColor = when (sub.selectionState) {
                NetworkSelectionState.MANUAL -> RfColors.AccentMint
                NetworkSelectionState.AUTO -> RfColors.AccentAmber
                NetworkSelectionState.UNKNOWN -> RfColors.TextMuted
            }
            val plmnText = when {
                !sub.networkPlmn.isNullOrBlank() -> PlmnRegistry.formatWithOwner(sub.networkPlmn)
                !sub.simPlmn.isNullOrBlank() -> "SIM ${sub.simPlmn}"
                else -> "Not Camped"
            }
            val modeLabel = if (isDual) {
                when (sub.selectionState) {
                    NetworkSelectionState.MANUAL -> "MANUAL"
                    NetworkSelectionState.AUTO -> "AUTO SELECT"
                    NetworkSelectionState.UNKNOWN -> "MODE: —"
                }
            } else {
                sub.selectionState.shortLabel
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .background(RfColors.BgSurface)
                    .border(1.dp, RfColors.BorderHairline, RoundedCornerShape(12.dp))
                    .clickable { onOpenSimSettings(sub.subscriptionId) }
                    .padding(11.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false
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
                        text = plmnText,
                        color = RfColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = modeLabel,
                        color = modeColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = "${sub.servingCount}S/${sub.neighborCount}N",
                        color = RfColors.TextSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

internal fun openOperatorSelectionSettings(context: Context, subId: Int?) {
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
    Toast.makeText(context, "Open Settings > Network & internet > SIMs", Toast.LENGTH_LONG).show()
}
