package com.flow.yandexmusic.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flow.yandexmusic.audio.dsp.EqualizerPresets
import com.flow.yandexmusic.ui.components.FlowPillChip
import com.flow.yandexmusic.ui.theme.FlowTheme
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerSheet(
    enabled: Boolean,
    presetId: String,
    preampDb: Float,
    bandsDb: List<Float>,
    isBypassedForBitPerfect: Boolean,
    onDismiss: () -> Unit,
    onUpdate: (enabled: Boolean, presetId: String, preampDb: Float, bandsDb: List<Float>) -> Unit,
    onSelectPreset: (String) -> Unit,
    onReset: () -> Unit,
    onBandChange: ((bandIndex: Int, gainDb: Float) -> Unit)? = null
) {
    val palette = FlowTheme.palette
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val eqInteractive = enabled && !isBypassedForBitPerfect

    var draftBands by remember { mutableStateOf(normalizeEqBands(bandsDb)) }
    var draftPreamp by remember { mutableFloatStateOf(preampDb.coerceIn(-12f, 12f)) }
    var isDraggingBand by remember { mutableStateOf(false) }
    var lastLocalBandTouchMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(presetId, bandsDb) {
        if (!isDraggingBand && (System.currentTimeMillis() - lastLocalBandTouchMs) > 450L) {
            draftBands = normalizeEqBands(bandsDb)
        }
    }
    LaunchedEffect(presetId, preampDb) {
        if ((System.currentTimeMillis() - lastLocalBandTouchMs) > 450L) {
            draftPreamp = preampDb.coerceIn(-12f, 12f)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.surface,
        contentColor = palette.fg
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "10-полосный эквалайзер",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Biquad IIR · Real-time AudioProcessor",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.fg40,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextButton(
                        onClick = {
                            lastLocalBandTouchMs = 0L
                            draftPreamp = 0f
                            draftBands = EqualizerPresets.FLAT.bandGainsDb.toList()
                            onReset()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Filled.RestartAlt, null, modifier = Modifier.size(16.dp), tint = palette.fg60)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Сброс", fontSize = 12.sp, color = palette.fg60, maxLines = 1)
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { onUpdate(it, presetId, draftPreamp, draftBands) },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = palette.accent,
                            checkedThumbColor = palette.onAccent
                        )
                    )
                }
            }

            if (isBypassedForBitPerfect) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.accent.copy(alpha = 0.14f))
                        .border(1.dp, palette.accent.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Filled.Usb, null, tint = palette.accent, modifier = Modifier.size(18.dp))
                    Text(
                        text = "Активен Bit-Perfect USB DAC: эквалайзер аппаратно обойдён для побитового вывода.",
                        fontSize = 12.sp,
                        color = palette.fg
                    )
                }
            }

            // Smooth Bezier EQ Frequency Response Curve
            EqCurvePreview(
                bandsDb = draftBands,
                enabled = eqInteractive
            )

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 2.dp)
            ) {
                items(EqualizerPresets.ALL, key = { it.id }) { preset ->
                    FlowPillChip(
                        label = preset.title,
                        selected = preset.id == presetId,
                        onClick = {
                            lastLocalBandTouchMs = 0L
                            draftPreamp = preset.preampDb
                            draftBands = preset.bandGainsDb.toList()
                            onSelectPreset(preset.id)
                        }
                    )
                }
            }

            // Preamp control strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.surfaceComponent)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Preamp",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.fg80,
                    modifier = Modifier.width(54.dp)
                )
                Slider(
                    value = draftPreamp.coerceIn(-12f, 12f),
                    onValueChange = { next ->
                        lastLocalBandTouchMs = System.currentTimeMillis()
                        draftPreamp = next.coerceIn(-12f, 12f)
                        onUpdate(enabled, "custom", draftPreamp, draftBands)
                    },
                    valueRange = -12f..12f,
                    enabled = eqInteractive,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = palette.accent,
                        activeTrackColor = palette.accent,
                        inactiveTrackColor = palette.surfaceComponentHover
                    )
                )
                val sign = if (draftPreamp > 0.05f) "+" else ""
                Text(
                    text = "$sign${String.format(Locale.US, "%.1f", draftPreamp)}",
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (eqInteractive) palette.accent else palette.fg40,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(42.dp)
                )
            }

            // 10-band vertical audio console rack
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surfaceComponent)
                    .border(0.75.dp, palette.border, RoundedCornerShape(16.dp))
                    .padding(horizontal = 8.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                EqualizerPresets.BAND_LABELS.forEachIndexed { idx, label ->
                    val gain = draftBands.getOrElse(idx) { 0f }
                    EqVerticalFader(
                        label = label,
                        valueDb = gain,
                        enabled = eqInteractive,
                        onDragActiveChange = { dragging ->
                            isDraggingBand = dragging
                            if (!dragging) {
                                lastLocalBandTouchMs = System.currentTimeMillis()
                            }
                        },
                        onValueChange = { next ->
                            val clamped = next.coerceIn(-12f, 12f)
                            lastLocalBandTouchMs = System.currentTimeMillis()
                            val updated = draftBands.toMutableList()
                            while (updated.size < EqualizerPresets.BAND_COUNT) updated.add(0f)
                            updated[idx] = clamped
                            draftBands = updated
                            if (onBandChange != null) {
                                onBandChange(idx, clamped)
                            } else {
                                onUpdate(enabled, "custom", draftPreamp, updated)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun EqCurvePreview(
    bandsDb: List<Float>,
    enabled: Boolean
) {
    val palette = FlowTheme.palette
    val lineColor = if (enabled) palette.accent else palette.fg40
    val zeroLineColor = palette.borderHover
    val bgColor = palette.surfaceComponent

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(78.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .border(0.75.dp, palette.border, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        val midY = size.height / 2f
        drawLine(
            color = zeroLineColor,
            start = Offset(0f, midY),
            end = Offset(size.width, midY),
            strokeWidth = 1.dp.toPx()
        )
        val count = EqualizerPresets.BAND_COUNT
        val stepX = size.width / (count - 1).coerceAtLeast(1)
        val points = (0 until count).map { i ->
            val db = bandsDb.getOrElse(i) { 0f }.coerceIn(-12f, 12f)
            val norm = (1f - (db + 12f) / 24f)
            Offset(i * stepX, norm * size.height)
        }

        val strokePath = Path()
        val fillPath = Path()
        if (points.isNotEmpty()) {
            strokePath.moveTo(points[0].x, points[0].y)
            fillPath.moveTo(points[0].x, size.height)
            fillPath.lineTo(points[0].x, points[0].y)
            for (i in 0 until points.lastIndex) {
                val p0 = points[i]
                val p1 = points[i + 1]
                val midX = (p0.x + p1.x) / 2f
                strokePath.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
                fillPath.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
            }
            fillPath.lineTo(points.last().x, size.height)
            fillPath.close()

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        lineColor.copy(alpha = if (enabled) 0.28f else 0.10f),
                        Color.Transparent
                    )
                )
            )
            drawPath(
                path = strokePath,
                color = lineColor,
                style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
            )
            points.forEach { pt ->
                drawCircle(color = lineColor, radius = 3.dp.toPx(), center = pt)
            }
        }
    }
}

@Composable
private fun EqVerticalFader(
    label: String,
    valueDb: Float,
    enabled: Boolean,
    onDragActiveChange: (Boolean) -> Unit,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = FlowTheme.palette
    val activeColor = if (enabled) palette.accent else palette.fg40
    val clamped = valueDb.coerceIn(-12f, 12f)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnDragActiveChange by rememberUpdatedState(onDragActiveChange)
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = String.format(Locale.US, "%+.0f", clamped),
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled && kotlin.math.abs(clamped) >= 0.5f) palette.accent else palette.fg40
        )

        Box(
            modifier = Modifier
                .width(28.dp)
                .height(148.dp)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (!currentEnabled) return@detectTapGestures
                        val norm = (1f - (offset.y / size.height.toFloat())).coerceIn(0f, 1f)
                        currentOnValueChange(norm * 24f - 12f)
                    }
                }
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { startOffset ->
                            if (!currentEnabled) return@detectVerticalDragGestures
                            currentOnDragActiveChange(true)
                            val norm = (1f - (startOffset.y / size.height.toFloat())).coerceIn(0f, 1f)
                            currentOnValueChange(norm * 24f - 12f)
                        },
                        onDragEnd = { currentOnDragActiveChange(false) },
                        onDragCancel = { currentOnDragActiveChange(false) },
                        onVerticalDrag = { change, _ ->
                            if (!currentEnabled) return@detectVerticalDragGestures
                            change.consume()
                            val norm = (1f - (change.position.y / size.height.toFloat())).coerceIn(0f, 1f)
                            currentOnValueChange(norm * 24f - 12f)
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(
                modifier = Modifier
                    .width(24.dp)
                    .fillMaxHeight()
            ) {
                val trackW = 4.dp.toPx()
                val trackX = (size.width - trackW) / 2f
                val midY = size.height / 2f

                // Track background
                drawRoundRect(
                    color = palette.surfaceComponentHover,
                    topLeft = Offset(trackX, 0f),
                    size = Size(trackW, size.height),
                    cornerRadius = CornerRadius(trackW / 2f, trackW / 2f)
                )

                // Center 0dB tick
                drawLine(
                    color = palette.borderHover,
                    start = Offset(trackX - 3.dp.toPx(), midY),
                    end = Offset(trackX + trackW + 3.dp.toPx(), midY),
                    strokeWidth = 1.dp.toPx()
                )

                val norm = (clamped + 12f) / 24f
                val thumbY = (1f - norm) * size.height

                // Active gain fill from 0dB center to thumb
                val topY = minOf(midY, thumbY)
                val barH = kotlin.math.abs(midY - thumbY)
                if (barH > 0.5f) {
                    drawRoundRect(
                        color = activeColor,
                        topLeft = Offset(trackX, topY),
                        size = Size(trackW, barH),
                        cornerRadius = CornerRadius(trackW / 2f, trackW / 2f)
                    )
                }

                // Thumb
                drawCircle(
                    color = activeColor,
                    radius = 6.5.dp.toPx(),
                    center = Offset(size.width / 2f, thumbY.coerceIn(6.5.dp.toPx(), size.height - 6.5.dp.toPx()))
                )
                drawCircle(
                    color = palette.surface,
                    radius = 2.5.dp.toPx(),
                    center = Offset(size.width / 2f, thumbY.coerceIn(6.5.dp.toPx(), size.height - 6.5.dp.toPx()))
                )
            }
        }

        Text(
            text = label,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            color = palette.fg60,
            maxLines = 1
        )
    }
}

private fun normalizeEqBands(bandsDb: List<Float>): List<Float> =
    List(EqualizerPresets.BAND_COUNT) { idx ->
        (bandsDb.getOrNull(idx) ?: 0f).coerceIn(-12f, 12f)
    }
