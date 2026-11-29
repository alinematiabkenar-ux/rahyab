package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.online.GroundedMapSource
import com.example.data.online.MapsGroundingUiState
import com.example.data.search.PlaceSearchResult
import com.example.i18n.LocalAppStrings
import com.example.ui.theme.CyanBeacon

@Composable
internal fun GoogleMapsGroundingAnswerCard(
    state: MapsGroundingUiState,
    onRetry: () -> Unit,
    onSelectMatchedPlace: (PlaceSearchResult) -> Unit,
    modifier: Modifier = Modifier
) {
    if (state is MapsGroundingUiState.Idle) return
    val strings = LocalAppStrings.current
    val context = LocalContext.current

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, CyanBeacon.copy(alpha = 0.45f)),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("google_maps_grounding_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.TravelExplore,
                        contentDescription = strings.googleMapsLiveBadge,
                        tint = CyanBeacon,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = strings.googleMapsLiveBadge,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = CyanBeacon
                    )
                }
                Text(
                    text = strings.googleMapsLiveAttribution,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("google_maps_grounding_attribution")
                )
            }

            when (state) {
                is MapsGroundingUiState.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .padding(vertical = 4.dp)
                            .testTag("google_maps_grounding_loading")
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = CyanBeacon
                        )
                        Text(
                            text = strings.askingGoogleMapsLive,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                is MapsGroundingUiState.Error -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("google_maps_grounding_error")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onRetry,
                            modifier = Modifier.testTag("google_maps_grounding_retry_button")
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = strings.placeLiveInfoRetry, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(strings.placeLiveInfoRetry)
                        }
                    }
                }
                is MapsGroundingUiState.Success -> {
                    if (state.result.summaryText.isNotBlank()) {
                        Text(
                            text = state.result.summaryText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.testTag("google_maps_grounding_summary")
                        )
                    }
                    if (state.result.sources.isNotEmpty()) {
                        Text(
                            text = strings.googleMapsLiveSourcesTitle,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        GroundedSourcesRow(
                            sources = state.result.sources,
                            onOpenUri = { uri -> openExternalMapsUri(context, uri) },
                            onSelectMatchedPlace = onSelectMatchedPlace
                        )
                    }
                }
                is MapsGroundingUiState.Idle -> Unit
            }
        }
    }
}

@Composable
internal fun PlaceLiveInsightsCard(
    state: MapsGroundingUiState,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (state is MapsGroundingUiState.Idle) return
    val strings = LocalAppStrings.current
    val context = LocalContext.current

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.62f),
        border = BorderStroke(1.dp, CyanBeacon.copy(alpha = 0.45f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("place_live_insights_card")
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.TravelExplore,
                        contentDescription = strings.placeLiveInfoTitle,
                        tint = CyanBeacon,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = strings.placeLiveInfoTitle,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = CyanBeacon,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("close_place_live_insights_button")
                ) {
                    Icon(Icons.Filled.Close, contentDescription = strings.close, modifier = Modifier.size(16.dp))
                }
            }

            when (state) {
                is MapsGroundingUiState.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .padding(vertical = 4.dp)
                            .testTag("place_live_insights_loading")
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = CyanBeacon)
                        Text(
                            text = strings.placeLiveInfoLoading,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                is MapsGroundingUiState.Error -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("place_live_insights_error")
                    ) {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onRetry,
                            modifier = Modifier.testTag("place_live_insights_retry_button")
                        ) {
                            Text(strings.placeLiveInfoRetry)
                        }
                    }
                }
                is MapsGroundingUiState.Success -> {
                    if (state.result.summaryText.isNotBlank()) {
                        Text(
                            text = state.result.summaryText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 132.dp)
                                .verticalScroll(rememberScrollState())
                                .testTag("place_live_insights_summary")
                        )
                    }
                    if (state.result.sources.isNotEmpty()) {
                        GroundedSourcesRow(
                            sources = state.result.sources,
                            onOpenUri = { uri -> openExternalMapsUri(context, uri) },
                            onSelectMatchedPlace = null
                        )
                    }
                    Text(
                        text = strings.googleMapsLiveAttribution,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("place_live_insights_attribution")
                    )
                }
                is MapsGroundingUiState.Idle -> Unit
            }
        }
    }
}

@Composable
private fun GroundedSourcesRow(
    sources: List<GroundedMapSource>,
    onOpenUri: (String) -> Unit,
    onSelectMatchedPlace: ((PlaceSearchResult) -> Unit)?
) {
    val strings = LocalAppStrings.current
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(sources, key = { it.placeId.ifBlank { it.uri } }) { source ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                modifier = Modifier.testTag("grounded_map_source_chip")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .height(36.dp)
                            .clickable { onOpenUri(source.uri) }
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Map,
                            contentDescription = strings.openInGoogleMapsAction,
                            tint = CyanBeacon,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = source.title,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = strings.openInGoogleMapsAction,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    val matched = source.localMatchedPlace
                    if (matched != null && onSelectMatchedPlace != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier
                                .height(32.dp)
                                .clickable { onSelectMatchedPlace(matched) }
                                .testTag("grounded_source_route_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Directions,
                                    contentDescription = strings.googleMapsLiveRouteAction,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = strings.googleMapsLiveRouteAction,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun openExternalMapsUri(context: android.content.Context, uri: String) {
    if (uri.isBlank()) return
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
