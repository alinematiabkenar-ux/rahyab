package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.example.map.MapDetailToggle
import com.example.map.MapDisplayMode

/**
 * S3/S4: 100% original RahYab Compose Canvas illustrations for:
 * - Map type thumbnail fallbacks (Default, Satellite, Terrain, Simple)
 * - Soft animated shimmer placeholder while MapSnapshotter renders
 * - All 8 Map Details tiles (3D buildings, Places, Transit, Biking, Road alerts, Parking, Relief shading, Labels)
 */
@Composable
fun MapThumbnailShimmerPlaceholder(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "thumb_shimmer")
    val shift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1050, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_shift"
    )
    val base = MaterialTheme.colorScheme.surfaceVariant
    val highlight = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(base, highlight, base),
                    start = Offset(-120f + 360f * shift, 0f),
                    end = Offset(120f + 360f * shift, 240f)
                )
            )
    )
}

@Composable
fun MapTypeFallbackArtwork(
    mode: MapDisplayMode,
    isNightMode: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        when (mode) {
            MapDisplayMode.CITY -> drawDefaultMapFallback(isNightMode)
            MapDisplayMode.SATELLITE -> drawSatelliteMapFallback()
            MapDisplayMode.TERRAIN -> drawTerrainMapFallback(isNightMode)
            MapDisplayMode.DRIVE_SIMPLE -> drawSimpleMapFallback()
        }
    }
}

private fun DrawScope.drawDefaultMapFallback(isNight: Boolean) {
    val w = size.width
    val h = size.height
    // Pale land + soft park block + water corner
    drawRect(color = if (isNight) Color(0xFF1A2534) else Color(0xFFF3F1EA))
    drawRoundRect(
        color = if (isNight) Color(0xFF1E3A2F) else Color(0xFFCDE9C9),
        topLeft = Offset(w * 0.06f, h * 0.56f),
        size = Size(w * 0.34f, h * 0.36f),
        cornerRadius = CornerRadius(w * 0.08f)
    )
    val waterPath = Path().apply {
        moveTo(w * 0.58f, 0f)
        lineTo(w, 0f)
        lineTo(w, h * 0.42f)
        quadraticTo(w * 0.72f, h * 0.36f, w * 0.58f, 0f)
        close()
    }
    drawPath(waterPath, color = if (isNight) Color(0xFF163D5E) else Color(0xFF9AD0F5))
    // Two intersecting roads (arterial amber + secondary white)
    val roadCasing = if (isNight) Color(0xFF0F172A) else Color(0xFFD5CFC3)
    drawLine(roadCasing, Offset(0f, h * 0.36f), Offset(w, h * 0.54f), strokeWidth = w * 0.14f)
    drawLine(
        color = if (isNight) Color(0xFF334155) else Color.White,
        start = Offset(0f, h * 0.36f),
        end = Offset(w, h * 0.54f),
        strokeWidth = w * 0.095f
    )
    drawLine(roadCasing, Offset(w * 0.44f, 0f), Offset(w * 0.62f, h), strokeWidth = w * 0.17f)
    drawLine(
        color = if (isNight) Color(0xFFD97706) else Color(0xFFFCD34D),
        start = Offset(w * 0.44f, 0f),
        end = Offset(w * 0.62f, h),
        strokeWidth = w * 0.115f
    )
}

private fun DrawScope.drawSatelliteMapFallback() {
    val w = size.width
    val h = size.height
    drawRect(
        brush = Brush.linearGradient(
            colors = listOf(Color(0xFF1E3326), Color(0xFF2B3D30), Color(0xFF2A3238)),
            start = Offset.Zero,
            end = Offset(w, h)
        )
    )
    // Organic forest/field canopy patches for dark green/gray aerial texture
    drawCircle(Color(0xFF16291D), radius = w * 0.28f, center = Offset(w * 0.22f, h * 0.26f))
    drawCircle(Color(0xFF2F4733), radius = w * 0.24f, center = Offset(w * 0.78f, h * 0.24f))
    drawCircle(Color(0xFF3B434A), radius = w * 0.30f, center = Offset(w * 0.72f, h * 0.78f))
    drawCircle(Color(0xFF213726), radius = w * 0.22f, center = Offset(w * 0.24f, h * 0.80f))
    // Semi-transparent hybrid road curving across aerial texture
    val road = Path().apply {
        moveTo(0f, h * 0.72f)
        cubicTo(w * 0.32f, h * 0.60f, w * 0.54f, h * 0.34f, w, h * 0.24f)
    }
    drawPath(road, color = Color(0x660F172A), style = Stroke(width = w * 0.12f, cap = StrokeCap.Round))
    drawPath(road, color = Color(0xB8FDE047), style = Stroke(width = w * 0.065f, cap = StrokeCap.Round))
}

private fun DrawScope.drawTerrainMapFallback(isNight: Boolean) {
    val w = size.width
    val h = size.height
    drawRect(
        brush = Brush.verticalGradient(
            colors = if (isNight) {
                listOf(Color(0xFF1F2D27), Color(0xFF27392E), Color(0xFF1B2722))
            } else {
                listOf(Color(0xFFE7E2D1), Color(0xFFCFE0C3), Color(0xFFB7D1A9))
            }
        )
    )
    // Shaded layered hills
    val farHill = Path().apply {
        moveTo(0f, h * 0.56f)
        quadraticTo(w * 0.28f, h * 0.16f, w * 0.58f, h * 0.44f)
        quadraticTo(w * 0.80f, h * 0.20f, w, h * 0.48f)
        lineTo(w, h)
        lineTo(0f, h)
        close()
    }
    drawPath(farHill, color = if (isNight) Color(0xFF2E4337) else Color(0xFFA7C49A))
    val nearHill = Path().apply {
        moveTo(0f, h * 0.72f)
        quadraticTo(w * 0.36f, h * 0.42f, w * 0.72f, h * 0.68f)
        quadraticTo(w * 0.88f, h * 0.56f, w, h * 0.64f)
        lineTo(w, h)
        lineTo(0f, h)
        close()
    }
    drawPath(nearHill, color = if (isNight) Color(0xFF395244) else Color(0xFF8CB07E))
    // Winding road climbing across the hills
    val winding = Path().apply {
        moveTo(w * 0.12f, h)
        cubicTo(w * 0.16f, h * 0.72f, w * 0.76f, h * 0.68f, w * 0.44f, h * 0.46f)
        cubicTo(w * 0.28f, h * 0.35f, w * 0.64f, h * 0.24f, w * 0.76f, h * 0.10f)
    }
    drawPath(winding, color = Color(0x88334155), style = Stroke(width = w * 0.095f, cap = StrokeCap.Round))
    drawPath(winding, color = if (isNight) Color(0xFFE2E8F0) else Color(0xFFFFFBEB), style = Stroke(width = w * 0.055f, cap = StrokeCap.Round))
}

private fun DrawScope.drawSimpleMapFallback() {
    val w = size.width
    val h = size.height
    // Plain dark background with one bold clear road
    drawRect(color = Color(0xFF0E1726))
    val road = Path().apply {
        moveTo(w * 0.28f, h)
        cubicTo(w * 0.32f, h * 0.62f, w * 0.64f, h * 0.44f, w * 0.68f, 0f)
    }
    drawPath(road, color = Color(0xFF1E3A5F), style = Stroke(width = w * 0.22f, cap = StrokeCap.Round))
    drawPath(road, color = Color(0xFF14B8A6), style = Stroke(width = w * 0.13f, cap = StrokeCap.Round))
}

@Composable
fun MapDetailTileArtwork(
    toggle: MapDetailToggle,
    isNightMode: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val bg = if (isNightMode) Color(0xFF162133) else Color(0xFFF1F5F9)
        drawRect(color = bg)
        when (toggle) {
            MapDetailToggle.BUILDINGS_3D -> drawBuildings3DIcon(isNightMode, accentColor)
            MapDetailToggle.PLACES -> drawPlacesIcon(isNightMode)
            MapDetailToggle.TRANSIT -> drawTransitIcon(isNightMode)
            MapDetailToggle.BIKING -> drawBikingIcon(isNightMode)
            MapDetailToggle.ROAD_ALERTS -> drawRoadAlertsIcon(isNightMode)
            MapDetailToggle.PARKING -> drawParkingIcon()
            MapDetailToggle.RELIEF_SHADING -> drawReliefShadingIcon(isNightMode)
            MapDetailToggle.LABELS -> drawLabelsIcon(isNightMode, accentColor)
        }
    }
}

private fun DrawScope.drawBuildings3DIcon(isNight: Boolean, accent: Color) {
    val w = size.width; val h = size.height
    val top1 = if (isNight) Color(0xFF64748B) else Color(0xFFCBD5E1)
    val left1 = if (isNight) Color(0xFF334155) else Color(0xFF94A3B8)
    val right1 = if (isNight) Color(0xFF475569) else Color(0xFF64748B)
    // Back isometric block
    drawIsometricBlock(cx = w * 0.34f, baseY = h * 0.78f, halfW = w * 0.18f, depth = h * 0.09f, height = h * 0.32f, top1, left1, right1)
    // Front taller teal-roofed block
    drawIsometricBlock(
        cx = w * 0.62f, baseY = h * 0.82f, halfW = w * 0.21f, depth = h * 0.10f, height = h * 0.44f,
        topColor = accent.copy(alpha = 0.85f),
        leftColor = if (isNight) Color(0xFF1E3A5F) else Color(0xFF0F766E),
        rightColor = if (isNight) Color(0xFF0F766E) else Color(0xFF14B8A6)
    )
}

private fun DrawScope.drawIsometricBlock(
    cx: Float, baseY: Float, halfW: Float, depth: Float, height: Float,
    topColor: Color, leftColor: Color, rightColor: Color
) {
    val topY = baseY - height
    val leftFace = Path().apply {
        moveTo(cx - halfW, topY); lineTo(cx, topY + depth); lineTo(cx, baseY + depth); lineTo(cx - halfW, baseY); close()
    }
    val rightFace = Path().apply {
        moveTo(cx, topY + depth); lineTo(cx + halfW, topY); lineTo(cx + halfW, baseY); lineTo(cx, baseY + depth); close()
    }
    val topFace = Path().apply {
        moveTo(cx, topY - depth); lineTo(cx + halfW, topY); lineTo(cx, topY + depth); lineTo(cx - halfW, topY); close()
    }
    drawPath(leftFace, leftColor)
    drawPath(rightFace, rightColor)
    drawPath(topFace, topColor)
}

private fun DrawScope.drawPlacesIcon(isNight: Boolean) {
    val w = size.width; val h = size.height
    val grid = if (isNight) Color(0xFF273549) else Color(0xFFE2E8F0)
    drawLine(grid, Offset(0f, h * 0.68f), Offset(w, h * 0.56f), strokeWidth = w * 0.08f)
    drawLine(grid, Offset(w * 0.36f, 0f), Offset(w * 0.52f, h), strokeWidth = w * 0.08f)
    // Secondary small pins
    drawCircle(Color(0xFFF59E0B), radius = w * 0.085f, center = Offset(w * 0.26f, h * 0.34f))
    drawCircle(Color.White, radius = w * 0.035f, center = Offset(w * 0.26f, h * 0.34f))
    drawCircle(Color(0xFF10B981), radius = w * 0.085f, center = Offset(w * 0.76f, h * 0.66f))
    drawCircle(Color.White, radius = w * 0.035f, center = Offset(w * 0.76f, h * 0.66f))
    // Primary teardrop map pin
    val cx = w * 0.52f; val cy = h * 0.42f; val r = w * 0.17f
    val pin = Path().apply {
        moveTo(cx, cy + r * 1.95f)
        cubicTo(cx - r * 1.1f, cy + r * 0.75f, cx - r, cy - r * 0.1f, cx, cy - r)
        cubicTo(cx + r, cy - r * 0.1f, cx + r * 1.1f, cy + r * 0.75f, cx, cy + r * 1.95f)
        close()
    }
    drawPath(pin, Color(0xFFEF4444))
    drawCircle(Color.White, radius = r * 0.42f, center = Offset(cx, cy))
}

private fun DrawScope.drawTransitIcon(isNight: Boolean) {
    val w = size.width; val h = size.height
    // Two crisp transit lines (sky blue + amber) with station stops
    drawLine(Color(0xFF0284C7), Offset(w * 0.12f, h * 0.76f), Offset(w * 0.88f, h * 0.24f), strokeWidth = w * 0.095f, cap = StrokeCap.Round)
    drawLine(Color(0xFFF59E0B), Offset(w * 0.18f, h * 0.24f), Offset(w * 0.82f, h * 0.76f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
    val stationFill = if (isNight) Color(0xFF0F172A) else Color.White
    listOf(Offset(w * 0.28f, h * 0.65f), Offset(w * 0.50f, h * 0.50f), Offset(w * 0.72f, h * 0.35f)).forEach { pt ->
        drawCircle(stationFill, radius = w * 0.08f, center = pt)
        drawCircle(Color(0xFF0284C7), radius = w * 0.08f, center = pt, style = Stroke(width = w * 0.035f))
    }
}

private fun DrawScope.drawBikingIcon(isNight: Boolean) {
    val w = size.width; val h = size.height
    val green = Color(0xFF16A34A)
    val shared = Color(0xFF22C55E)
    // Solid bike lane + dashed shared path
    drawLine(green, Offset(w * 0.10f, h * 0.78f), Offset(w * 0.90f, h * 0.78f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
    drawLine(
        color = shared,
        start = Offset(w * 0.14f, h * 0.22f),
        end = Offset(w * 0.86f, h * 0.22f),
        strokeWidth = w * 0.06f,
        cap = StrokeCap.Round,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(w * 0.10f, w * 0.08f))
    )
    // Geometric bicycle silhouette in the center
    val wheelR = w * 0.125f
    val yW = h * 0.56f
    val leftW = Offset(w * 0.31f, yW)
    val rightW = Offset(w * 0.69f, yW)
    val bikeColor = if (isNight) Color(0xFF4ADE80) else Color(0xFF15803D)
    val strokeW = w * 0.048f
    drawCircle(bikeColor, radius = wheelR, center = leftW, style = Stroke(width = strokeW))
    drawCircle(bikeColor, radius = wheelR, center = rightW, style = Stroke(width = strokeW))
    val crank = Offset(w * 0.49f, yW)
    val seat = Offset(w * 0.42f, h * 0.38f)
    val stem = Offset(w * 0.61f, h * 0.38f)
    drawLine(bikeColor, leftW, crank, strokeWidth = strokeW, cap = StrokeCap.Round)
    drawLine(bikeColor, leftW, seat, strokeWidth = strokeW, cap = StrokeCap.Round)
    drawLine(bikeColor, crank, seat, strokeWidth = strokeW, cap = StrokeCap.Round)
    drawLine(bikeColor, crank, stem, strokeWidth = strokeW, cap = StrokeCap.Round)
    drawLine(bikeColor, seat, stem, strokeWidth = strokeW, cap = StrokeCap.Round)
    drawLine(bikeColor, stem, rightW, strokeWidth = strokeW, cap = StrokeCap.Round)
}

private fun DrawScope.drawRoadAlertsIcon(isNight: Boolean) {
    val w = size.width; val h = size.height
    // Warning triangle (amber) + traffic signal pill
    val tri = Path().apply {
        moveTo(w * 0.40f, h * 0.18f)
        lineTo(w * 0.68f, h * 0.76f)
        lineTo(w * 0.12f, h * 0.76f)
        close()
    }
    drawPath(tri, Color(0xFFF59E0B))
    drawPath(tri, color = if (isNight) Color(0xFFFEF08A) else Color(0xFF0F172A), style = Stroke(width = w * 0.045f, join = StrokeJoin.Round))
    drawLine(Color(0xFF0F172A), Offset(w * 0.40f, h * 0.36f), Offset(w * 0.40f, h * 0.56f), strokeWidth = w * 0.055f, cap = StrokeCap.Round)
    drawCircle(Color(0xFF0F172A), radius = w * 0.032f, center = Offset(w * 0.40f, h * 0.66f))
    // Compact signal housing on the right
    drawRoundRect(
        color = Color(0xFF1E293B),
        topLeft = Offset(w * 0.70f, h * 0.24f),
        size = Size(w * 0.18f, h * 0.52f),
        cornerRadius = CornerRadius(w * 0.06f)
    )
    drawCircle(Color(0xFFEF4444), radius = w * 0.046f, center = Offset(w * 0.79f, h * 0.35f))
    drawCircle(Color(0xFFFACC15), radius = w * 0.046f, center = Offset(w * 0.79f, h * 0.50f))
    drawCircle(Color(0xFF22C55E), radius = w * 0.046f, center = Offset(w * 0.79f, h * 0.65f))
}

private fun DrawScope.drawParkingIcon() {
    val w = size.width; val h = size.height
    // Blue rounded Parking sign + crisp geometric "P"
    drawRoundRect(
        color = Color(0xFF1D4ED8),
        topLeft = Offset(w * 0.18f, h * 0.16f),
        size = Size(w * 0.64f, h * 0.68f),
        cornerRadius = CornerRadius(w * 0.15f)
    )
    val strokeW = w * 0.085f
    // Vertical stem of P
    drawLine(Color.White, Offset(w * 0.40f, h * 0.32f), Offset(w * 0.40f, h * 0.68f), strokeWidth = strokeW, cap = StrokeCap.Round)
    // Bowl of P
    val bowl = Path().apply {
        moveTo(w * 0.40f, h * 0.32f)
        lineTo(w * 0.56f, h * 0.32f)
        cubicTo(w * 0.68f, h * 0.32f, w * 0.68f, h * 0.52f, w * 0.56f, h * 0.52f)
        lineTo(w * 0.40f, h * 0.52f)
    }
    drawPath(bowl, Color.White, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.drawReliefShadingIcon(isNight: Boolean) {
    val w = size.width; val h = size.height
    // Topographic contours + shaded slope
    val ridge1 = Path().apply {
        moveTo(0f, h * 0.74f)
        quadraticTo(w * 0.35f, h * 0.24f, w * 0.65f, h * 0.52f)
        quadraticTo(w * 0.85f, h * 0.32f, w, h * 0.56f)
        lineTo(w, h); lineTo(0f, h); close()
    }
    drawPath(ridge1, color = if (isNight) Color(0xFF2D4339) else Color(0xFFA8C69F))
    val shadowSlope = Path().apply {
        moveTo(w * 0.35f, h * 0.49f)
        quadraticTo(w * 0.52f, h * 0.56f, w * 0.65f, h * 0.52f)
        lineTo(w * 0.72f, h); lineTo(w * 0.35f, h); close()
    }
    drawPath(shadowSlope, color = if (isNight) Color(0x550F172A) else Color(0x33475569))
    val contourColor = if (isNight) Color(0xFF94A3B8) else Color(0xFF52796F)
    for (i in 0..2) {
        val dy = i * h * 0.14f
        val contour = Path().apply {
            moveTo(w * 0.08f, h * 0.64f + dy)
            quadraticTo(w * 0.38f, h * 0.36f + dy, w * 0.66f, h * 0.54f + dy)
            quadraticTo(w * 0.84f, h * 0.42f + dy, w * 0.94f, h * 0.52f + dy)
        }
        drawPath(contour, contourColor.copy(alpha = 0.75f), style = Stroke(width = w * 0.028f, cap = StrokeCap.Round))
    }
}

private fun DrawScope.drawLabelsIcon(isNight: Boolean, accent: Color) {
    val w = size.width; val h = size.height
    val roadCol = if (isNight) Color(0xFF334155) else Color(0xFFCBD5E1)
    drawLine(roadCol, Offset(0f, h * 0.74f), Offset(w, h * 0.36f), strokeWidth = w * 0.12f)
    // Floating street-name label pill
    drawRoundRect(
        color = if (isNight) Color(0xFF0F172A) else Color.White,
        topLeft = Offset(w * 0.14f, h * 0.24f),
        size = Size(w * 0.72f, h * 0.26f),
        cornerRadius = CornerRadius(w * 0.08f)
    )
    drawRoundRect(
        color = accent,
        topLeft = Offset(w * 0.14f, h * 0.24f),
        size = Size(w * 0.72f, h * 0.26f),
        cornerRadius = CornerRadius(w * 0.08f),
        style = Stroke(width = w * 0.032f)
    )
    // Stylized text bars inside label pill + secondary place tag
    val textInk = if (isNight) Color(0xFFE2E8F0) else Color(0xFF1E293B)
    drawLine(textInk, Offset(w * 0.24f, h * 0.37f), Offset(w * 0.72f, h * 0.37f), strokeWidth = w * 0.055f, cap = StrokeCap.Round)
    drawRoundRect(
        color = if (isNight) Color(0xFF1E293B) else Color.White,
        topLeft = Offset(w * 0.30f, h * 0.62f),
        size = Size(w * 0.52f, h * 0.19f),
        cornerRadius = CornerRadius(w * 0.06f)
    )
    drawLine(textInk.copy(alpha = 0.75f), Offset(w * 0.38f, h * 0.715f), Offset(w * 0.72f, h * 0.715f), strokeWidth = w * 0.042f, cap = StrokeCap.Round)
}
