package com.flow.yandexmusic.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMCoverURLBuilder
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections

private object CoverColorCache {
    private val map = Collections.synchronizedMap(
        object : LinkedHashMap<String, Color>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Color>?): Boolean = size > 120
        }
    )

    fun get(key: String): Color? = map[key]
    fun put(key: String, color: Color) {
        map[key] = color
    }
}

/**
 * Extracts a harmonious atmospheric accent color from cover artwork (offline file or remote URL),
 * smoothly animating transitions between tracks/albums.
 */
@Composable
fun rememberCoverAccentColor(
    coverUri: String?,
    offlineTrackId: String? = null,
    fallback: Color = FlowTheme.palette.accent
): State<Color> {
    val context = LocalContext.current
    val imageLoader = LocalFlowImageLoader.current ?: SingletonImageLoader.get(context)
    val offlineStore = LocalOfflineStorageStore.current
    val cacheKey = offlineTrackId?.takeIf { it.isNotBlank() } ?: coverUri.orEmpty()

    var rawColor by remember(cacheKey) {
        mutableStateOf(CoverColorCache.get(cacheKey) ?: fallback)
    }

    LaunchedEffect(cacheKey, fallback) {
        if (cacheKey.isBlank()) {
            rawColor = fallback
            return@LaunchedEffect
        }
        CoverColorCache.get(cacheKey)?.let { cached ->
            rawColor = cached
            return@LaunchedEffect
        }

        val model: Any? = withContext(Dispatchers.IO) {
            offlineTrackId?.let { offlineStore?.resolveCoverFile(it) }
                ?: YMCoverURLBuilder.buildUrl(coverUri, YMCoverSize.SMALL)
        }
        if (model == null) {
            rawColor = fallback
            return@LaunchedEffect
        }

        val extracted = runCatching {
            val request = ImageRequest.Builder(context)
                .data(model)
                .size(48)
                .allowHardware(false)
                .build()
            val result = imageLoader.execute(request)
            if (result is SuccessResult) {
                val bmp = result.image.toBitmap()
                withContext(Dispatchers.Default) { extractDominantColor(bmp, fallback) }
            } else {
                fallback
            }
        }.getOrDefault(fallback)

        CoverColorCache.put(cacheKey, extracted)
        rawColor = extracted
    }

    return animateColorAsState(
        targetValue = rawColor,
        animationSpec = tween(durationMillis = 550),
        label = "coverAccentColor"
    )
}

private fun extractDominantColor(bitmap: Bitmap, fallback: Color): Color {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return fallback

    val stepX = (width / 12).coerceAtLeast(1)
    val stepY = (height / 12).coerceAtLeast(1)
    val hsv = FloatArray(3)

    var bestR = 0f
    var bestG = 0f
    var bestB = 0f
    var totalWeight = 0f

    var fallbackR = 0f
    var fallbackG = 0f
    var fallbackB = 0f
    var fallbackCount = 0

    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            val pixel = bitmap.getPixel(x, y)
            val alpha = (pixel ushr 24) and 0xFF
            if (alpha >= 180) {
                val r = ((pixel ushr 16) and 0xFF) / 255f
                val g = ((pixel ushr 8) and 0xFF) / 255f
                val b = (pixel and 0xFF) / 255f

                fallbackR += r
                fallbackG += g
                fallbackB += b
                fallbackCount++

                android.graphics.Color.RGBToHSV(
                    (pixel ushr 16) and 0xFF,
                    (pixel ushr 8) and 0xFF,
                    pixel and 0xFF,
                    hsv
                )
                val sat = hsv[1]
                val value = hsv[2]
                // Prefer colorful, non-muddy, non-blown-out pixels
                if (sat > 0.18f && value in 0.16f..0.94f) {
                    val weight = (sat * 2.2f) * (1f - kotlin.math.abs(value - 0.55f) * 0.7f)
                    bestR += r * weight
                    bestG += g * weight
                    bestB += b * weight
                    totalWeight += weight
                }
            }
            x += stepX
        }
        y += stepY
    }

    val finalColor = when {
        totalWeight > 0.1f -> Color(
            red = (bestR / totalWeight).coerceIn(0f, 1f),
            green = (bestG / totalWeight).coerceIn(0f, 1f),
            blue = (bestB / totalWeight).coerceIn(0f, 1f)
        )
        fallbackCount > 0 -> Color(
            red = (fallbackR / fallbackCount).coerceIn(0f, 1f),
            green = (fallbackG / fallbackCount).coerceIn(0f, 1f),
            blue = (fallbackB / fallbackCount).coerceIn(0f, 1f)
        )
        else -> fallback
    }

    // Clamp brightness/saturation slightly so backdrops always feel rich and legible
    val outHsv = FloatArray(3)
    android.graphics.Color.colorToHSV(
        android.graphics.Color.rgb(
            (finalColor.red * 255).toInt(),
            (finalColor.green * 255).toInt(),
            (finalColor.blue * 255).toInt()
        ),
        outHsv
    )
    outHsv[1] = outHsv[1].coerceIn(0.22f, 0.82f)
    outHsv[2] = outHsv[2].coerceIn(0.28f, 0.78f)
    return Color(android.graphics.Color.HSVToColor(outHsv))
}
