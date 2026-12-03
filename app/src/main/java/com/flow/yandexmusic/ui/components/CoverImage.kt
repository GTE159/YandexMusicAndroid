package com.flow.yandexmusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMCoverURLBuilder
import com.flow.yandexmusic.ui.theme.FlowTheme

private val CoverShape8 = RoundedCornerShape(8.dp)
private val CoverShape9 = RoundedCornerShape(9.dp)
private val CoverShape10 = RoundedCornerShape(10.dp)
private val CoverShape12 = RoundedCornerShape(12.dp)
private val CoverShape14 = RoundedCornerShape(14.dp)
private val CoverShape18 = RoundedCornerShape(18.dp)

private fun cachedCoverShape(cornerRadius: Dp): Shape = when (cornerRadius) {
    8.dp -> CoverShape8
    9.dp -> CoverShape9
    10.dp -> CoverShape10
    12.dp -> CoverShape12
    14.dp -> CoverShape14
    18.dp -> CoverShape18
    else -> RoundedCornerShape(cornerRadius)
}

@Composable
fun CoverImage(
    coverUri: String?,
    size: YMCoverSize = YMCoverSize.MEDIUM,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 10.dp,
    shape: Shape? = null,
    offlineTrackId: String? = null,
    showBorder: Boolean = size != YMCoverSize.SMALL,
    enableCrossfade: Boolean = size != YMCoverSize.SMALL,
    contentDescription: String? = null
) {
    val palette = FlowTheme.palette
    val context = LocalContext.current
    val density = LocalDensity.current
    val flowPipeline = LocalFlowImagePipeline.current
    val imageLoader = LocalFlowImageLoader.current ?: SingletonImageLoader.get(context)
    val offlineStore = LocalOfflineStorageStore.current
    val peerCoverRev = flowPipeline?.peerCoverRevision?.collectAsStateWithLifecycle()?.value ?: 0
    val resolvedShape = shape ?: remember(cornerRadius) { cachedCoverShape(cornerRadius) }

    val targetPx = remember(size, density) {
        with(density) {
            when (size) {
                YMCoverSize.SMALL -> 56.dp.roundToPx().coerceAtLeast(100)
                YMCoverSize.MEDIUM -> 140.dp.roundToPx().coerceAtLeast(200)
                YMCoverSize.ARTWORK -> 220.dp.roundToPx().coerceAtLeast(300)
                YMCoverSize.LARGE -> 360.dp.roundToPx().coerceAtLeast(400)
            }
        }
    }

    val model: ImageRequest? = remember(coverUri, size, offlineTrackId, targetPx, enableCrossfade, peerCoverRev) {
        val localFile = offlineTrackId?.let { offlineStore?.resolveCoverFile(it) }
            ?: flowPipeline?.peerCoverFileResolver?.invoke(coverUri, offlineTrackId)
        val data: Any = localFile ?: YMCoverURLBuilder.buildUrl(coverUri, size) ?: return@remember null
        ImageRequest.Builder(context)
            .data(data)
            .size(targetPx)
            .crossfade(if (enableCrossfade) 180 else 0)
            .build()
    }

    Box(
        modifier = modifier
            .clip(resolvedShape)
            .background(palette.surfaceComponent)
            .then(
                if (showBorder) Modifier.border(0.5.dp, palette.border, resolvedShape) else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        if (model != null) {
            AsyncImage(
                model = model,
                imageLoader = imageLoader,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Filled.MusicNote,
                contentDescription = contentDescription,
                tint = palette.fg40,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}
