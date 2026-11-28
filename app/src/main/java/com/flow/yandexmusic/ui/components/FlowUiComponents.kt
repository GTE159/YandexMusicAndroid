package com.flow.yandexmusic.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlin.math.cos
import kotlin.math.sin

/**
 * Applies top & horizontal safe drawing insets (status bar + display cutout) to foreground content
 * while allowing parent backgrounds/gradients to bleed edge-to-edge behind the notch/cutout.
 */
@Composable
fun Modifier.flowSafeTopPadding(): Modifier = this.windowInsetsPadding(
    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
)

@Composable
fun Modifier.flowSafeHorizontalPadding(): Modifier = this.windowInsetsPadding(
    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
)

/**
 * Unified modern screen header with optional back arrow, crisp bold title, subtitle, and actions.
 */
@Composable
fun FlowScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    applySafeTopInset: Boolean = true,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    val palette = FlowTheme.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (applySafeTopInset) Modifier.flowSafeTopPadding() else Modifier)
            .padding(horizontal = if (onBack != null) 10.dp else 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Назад",
                    tint = palette.fg
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = if (onBack != null) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                color = palette.fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.fg60,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            content = actions
        )
    }
}

/**
 * Modern pill-shaped filter/category/vibe chip with smooth color transition.
 */
@Composable
fun FlowPillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null
) {
    val palette = FlowTheme.palette
    val containerColor by animateColorAsState(
        targetValue = if (selected) palette.accent else palette.surfaceComponent,
        animationSpec = tween(220),
        label = "chipBg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) palette.onAccent else palette.fg80,
        animationSpec = tween(220),
        label = "chipFg"
    )

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
            .background(containerColor)
            .then(
                if (!selected) {
                    Modifier.border(0.75.dp, palette.border, RoundedCornerShape(FlowDesignTokens.PillRadius))
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(15.dp)
            )
        }
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Sleek borderless filled search pill used across Search and Favorites.
 */
@Composable
fun FlowSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    imeAction: ImeAction = ImeAction.Search,
    onSearch: () -> Unit = {}
) {
    val palette = FlowTheme.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surfaceComponent)
            .border(0.75.dp, palette.border, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Filled.Search,
            contentDescription = null,
            tint = palette.fg40,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    fontSize = 14.sp,
                    color = palette.fg40,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = palette.fg,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium
                ),
                cursorBrush = SolidColor(palette.accent),
                keyboardOptions = KeyboardOptions(imeAction = imeAction),
                keyboardActions = KeyboardActions(onSearch = { onSearch() }, onDone = { onSearch() }),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (value.isNotEmpty()) {
            IconButton(
                onClick = { onValueChange("") },
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Очистить",
                    tint = palette.fg60,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

/**
 * Circular icon action button with subtle tonal surface fill.
 */
@Composable
fun FlowTonalIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    tint: Color = FlowTheme.palette.fg80,
    containerColor: Color = FlowTheme.palette.surfaceComponent,
    enabled: Boolean = true
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(if (enabled) containerColor else containerColor.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else tint.copy(alpha = 0.35f),
            modifier = Modifier.size(size * 0.5f)
        )
    }
}

/**
 * Modern Spotify / Apple Music / Yandex Music inspired action row for Albums, Playlists, Favorites, Chart:
 * secondary icons on the left, Shuffle toggle + large circular Accent Play button on the right.
 */
@Composable
fun FlowDetailActionToolbar(
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    playEnabled: Boolean = true,
    modifier: Modifier = Modifier,
    secondaryActions: @Composable RowScope.() -> Unit = {}
) {
    val palette = FlowTheme.palette
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            content = secondaryActions
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            FlowTonalIconButton(
                icon = Icons.Filled.Shuffle,
                contentDescription = "Перемешать",
                onClick = onShuffle,
                size = 44.dp,
                tint = palette.fg,
                enabled = playEnabled
            )

            Box(
                modifier = Modifier
                    .size(54.dp)
                    .shadow(
                        elevation = if (playEnabled) 10.dp else 0.dp,
                        shape = CircleShape,
                        ambientColor = palette.accent.copy(alpha = 0.45f),
                        spotColor = palette.accent.copy(alpha = 0.45f)
                    )
                    .clip(CircleShape)
                    .background(if (playEnabled) palette.accent else palette.surfaceComponent)
                    .border(0.75.dp, palette.fg.copy(alpha = if (playEnabled) 0.22f else 0.08f), CircleShape)
                    .clickable(enabled = playEnabled, onClick = onPlay),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "Слушать",
                    tint = if (playEnabled) palette.onAccent else palette.fg40,
                    modifier = Modifier.size(30.dp)
                )
            }
        }
    }
}

/**
 * Smooth vertical atmospheric backdrop tinted by cover art color and fading seamlessly into `palette.bg`.
 */
@Composable
fun FlowHeroGradientBackdrop(
    dominantColor: Color,
    modifier: Modifier = Modifier
) {
    val palette = FlowTheme.palette
    val topAlpha = if (palette.isLight) 0.24f else 0.44f
    val midAlpha = if (palette.isLight) 0.08f else 0.15f
    Box(
        modifier = modifier.background(
            Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to dominantColor.copy(alpha = topAlpha),
                    0.45f to dominantColor.copy(alpha = midAlpha),
                    1.0f to palette.bg
                )
            )
        )
    )
}

/**
 * Animated ambient multi-orb glow used behind My Wave hero and Auth hero.
 * Uses drawWithCache so radial gradient brushes are allocated only when size/colors change,
 * and pauses infinite animations when the lifecycle is not RESUMED.
 */
@Composable
fun FlowAmbientGlow(
    primaryColor: Color,
    secondaryColor: Color,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val shouldAnimate = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val phase: Float
    val pulse: Float
    if (shouldAnimate) {
        val transition = rememberInfiniteTransition(label = "ambientGlow")
        val animPhase by transition.animateFloat(
            initialValue = 0f,
            targetValue = (2 * Math.PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = if (isActive) 7000 else 13000, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "orbPhase"
        )
        val animPulse by transition.animateFloat(
            initialValue = 0.88f,
            targetValue = if (isActive) 1.14f else 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = if (isActive) 2800 else 5000, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "orbPulse"
        )
        phase = animPhase
        pulse = animPulse
    } else {
        phase = 0f
        pulse = if (isActive) 1.0f else 0.94f
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val baseRadius1 = (size.minDimension * 0.56f).coerceAtLeast(1f)
                val baseRadius2 = (size.minDimension * 0.44f).coerceAtLeast(1f)
                val brush1 = Brush.radialGradient(
                    colors = listOf(
                        primaryColor.copy(alpha = if (isActive) 0.52f else 0.34f),
                        primaryColor.copy(alpha = 0.12f),
                        Color.Transparent
                    ),
                    center = Offset.Zero,
                    radius = baseRadius1
                )
                val brush2 = Brush.radialGradient(
                    colors = listOf(
                        secondaryColor.copy(alpha = if (isActive) 0.38f else 0.22f),
                        Color.Transparent
                    ),
                    center = Offset.Zero,
                    radius = baseRadius2
                )

                onDrawBehind {
                    val w = size.width
                    val h = size.height
                    val cx = w * 0.5f + cos(phase) * (w * 0.07f)
                    val cy = h * 0.46f + sin(phase) * (h * 0.06f)

                    translate(left = cx, top = cy) {
                        scale(scaleX = pulse, scaleY = pulse, pivot = Offset.Zero) {
                            drawCircle(
                                brush = brush1,
                                radius = baseRadius1,
                                center = Offset.Zero
                            )
                        }
                    }

                    val cx2 = w * 0.48f - sin(phase) * (w * 0.11f)
                    val cy2 = h * 0.54f + cos(phase * 0.8f) * (h * 0.08f)
                    val scale2 = 2f - pulse
                    translate(left = cx2, top = cy2) {
                        scale(scaleX = scale2, scaleY = scale2, pivot = Offset.Zero) {
                            drawCircle(
                                brush = brush2,
                                radius = baseRadius2,
                                center = Offset.Zero
                            )
                        }
                    }
                }
            }
    )
}

@Composable
fun FlowSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
    actionText: String? = null,
    onActionClick: (() -> Unit)? = null
) {
    val palette = FlowTheme.palette
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = palette.fg
        )
        if (!actionText.isNullOrBlank() && onActionClick != null) {
            Text(
                text = actionText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onActionClick)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}
