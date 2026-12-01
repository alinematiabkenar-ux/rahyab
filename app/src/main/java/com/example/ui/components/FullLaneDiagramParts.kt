package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.AppLanguage
import com.example.i18n.LocalAppStrings
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneSlotDecision
import com.example.ui.theme.JetBrainsMonoFamily

@Composable
internal fun LanePanelHeaderRow(
    distanceText: String?,
    exitNumber: String?,
    headerLabel: String?,
    compact: Boolean,
    language: AppLanguage
) {
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (!distanceText.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color.White.copy(alpha = 0.16f)
            ) {
                Text(
                    text = distanceText,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontFamily = if (language == AppLanguage.PERSIAN) MaterialTheme.typography.labelLarge.fontFamily else JetBrainsMonoFamily,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = if (compact) 12.sp else 14.sp
                    ),
                    color = Color.White,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                        .testTag("lane_panel_distance_text")
                )
            }
        }
        if (!exitNumber.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = Color(0xFFFFD54F)
            ) {
                Text(
                    text = "${strings.exitLabel} $exitNumber",
                    color = Color(0xFF0F172A),
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = if (compact) 11.sp else 12.sp,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                        .testTag("lane_panel_exit_badge")
                )
            }
        }
        if (!headerLabel.isNullOrBlank()) {
            Text(
                text = headerLabel,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = if (compact) 12.sp else 14.sp
                ),
                color = Color.White.copy(alpha = 0.92f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .testTag("lane_panel_maneuver_label")
            )
        }
    }
}

@Composable
internal fun LanePanelFooterPill(
    text: String,
    containerColor: Color,
    borderColor: Color,
    compact: Boolean,
    textTag: String,
    containerTag: String? = null
) {
    val baseMod = Modifier.fillMaxWidth()
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = if (containerTag != null) baseMod.testTag(containerTag) else baseMod
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.Bold,
                fontSize = if (compact) 13.sp else 15.sp
            ),
            color = Color.White,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = if (compact) 4.dp else 6.dp)
                .testTag(textTag)
        )
    }
}

internal fun buildLaneSlotContentDescription(
    index: Int,
    total: Int,
    slot: LaneSlotDecision
): String {
    val tierLabel = when {
        slot.isRestrictedForCars -> "Restricted lane"
        slot.tier == LaneHighlightTier.ACTIVE -> "Recommended lane"
        slot.tier == LaneHighlightTier.VALID -> "Allowed lane"
        else -> "Other lane"
    }
    val dirs = if (slot.directions.isEmpty()) {
        "unmarked"
    } else {
        slot.directions.joinToString(" and ") { it.name.lowercase().replace('_', ' ') }
    }
    return "Lane ${index + 1} of $total: $tierLabel ($dirs)"
}
