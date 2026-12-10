package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.LocalPharmacy
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.ReportProblem
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Traffic
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.navigation.ManeuverReference
import com.example.navigation.ReferencePhraseFormatter

/**
 * L4: High-contrast reference chip displayed inside the instruction banner for traffic lights
 * (icon + 1/2/3 badge), stop signs, or nearby city landmarks.
 */
@Composable
fun ManeuverReferenceBadgeChip(
    reference: ManeuverReference,
    language: AppLanguage,
    modifier: Modifier = Modifier
) {
    val label = ReferencePhraseFormatter.formatShortBannerLabel(reference, language)
    val icon: ImageVector = when (reference) {
        is ManeuverReference.TrafficLight -> Icons.Filled.Traffic
        is ManeuverReference.StopSign -> Icons.Filled.ReportProblem
        is ManeuverReference.Landmark -> landmarkIconForCategory(reference.categoryKey)
    }
    val accentBg = when (reference) {
        is ManeuverReference.TrafficLight -> Color(0xFF0F766E)
        is ManeuverReference.StopSign -> Color(0xFFB91C1C)
        is ManeuverReference.Landmark -> Color(0xFFB45309)
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = accentBg,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.72f)),
        modifier = modifier.testTag("maneuver_reference_chip")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(16.dp)
            )
            if (reference is ManeuverReference.TrafficLight) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = Color.White
                ) {
                    Text(
                        text = BilingualFormatter.formatNumber(reference.ordinal, language),
                        color = accentBg,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }
            Text(
                text = label,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun landmarkIconForCategory(categoryKey: String): ImageVector = when (categoryKey) {
    "fuel" -> Icons.Filled.LocalGasStation
    "coffee" -> Icons.Filled.LocalCafe
    "restaurant", "fast_food" -> Icons.Filled.Restaurant
    "pharmacy" -> Icons.Filled.LocalPharmacy
    "supermarket", "convenience" -> Icons.Filled.ShoppingCart
    "school" -> Icons.Filled.School
    "hospital" -> Icons.Filled.LocalHospital
    else -> Icons.Filled.Place
}
