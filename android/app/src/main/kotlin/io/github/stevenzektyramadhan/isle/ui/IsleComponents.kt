package io.github.stevenzektyramadhan.isle.ui

import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.stevenzektyramadhan.isle.R
import io.github.stevenzektyramadhan.isle.data.ArtworkLoader
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

fun Modifier.pressScale(pressed: Boolean, motionAllowed: Boolean, targetScale: Float = 0.94f): Modifier = composed {
    val scale by animateFloatAsState(
        targetValue = if (pressed && motionAllowed) targetScale else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "press-scale",
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

@Composable
fun IsleIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val motionAllowed = LocalMotionEnabled.current
    IconButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .defaultMinSize(minWidth = IsleSpacing.minTouchTarget, minHeight = IsleSpacing.minTouchTarget)
            .pressScale(pressed && enabled, motionAllowed, 0.90f),
        content = content,
    )
}

@Composable
fun PlayPauseButton(
    playing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String,
    iconSize: Dp = 30.dp,
    containerColor: Color = IsleColors.accent,
    contentColor: Color = IsleColors.onAccent,
    shape: Shape = CircleShape,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val motionAllowed = LocalMotionEnabled.current
    val haptics = LocalHapticFeedback.current
    Button(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        interactionSource = interactionSource,
        modifier = modifier
            .defaultMinSize(minWidth = IsleSpacing.minTouchTarget, minHeight = IsleSpacing.minTouchTarget)
            .pressScale(pressed, motionAllowed, 0.93f),
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
        contentPadding = PaddingValues(0.dp),
    ) {
        Icon(
            painter = painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
            contentDescription = description,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
fun TrackSeekBar(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    semanticsName: String,
    stateDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    previewText: String? = null,
) {
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val haptics = LocalHapticFeedback.current
    val motionAllowed = LocalMotionEnabled.current
    var dragging by remember { mutableStateOf(false) }
    var trackWidthPx by remember { mutableIntStateOf(0) }
    var bubbleWidthPx by remember { mutableIntStateOf(0) }

    val clampedValue = value.coerceIn(0f, 1f)
    val playedColor = if (enabled) IsleColors.accentInteractive else IsleColors.textSecondary.copy(alpha = 0.35f)
    val unplayedColor = if (enabled) IsleColors.sliderInactiveTrack else IsleColors.sliderInactiveTrack.copy(alpha = 0.45f)
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging && enabled) 1.28f else 1f,
        animationSpec = if (motionAllowed) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium) else snap(),
        label = "seekbar-thumb-scale",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .onSizeChanged { trackWidthPx = it.width }
            .semantics(mergeDescendants = true) {
                contentDescription = semanticsName
                this.stateDescription = stateDescription
                progressBarRangeInfo = ProgressBarRangeInfo(clampedValue, 0f..1f)
                if (enabled) {
                    setProgress { target ->
                        val next = target.coerceIn(0f, 1f)
                        currentOnValueChange(next)
                        currentOnValueChangeFinished()
                        true
                    }
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val width = size.width.coerceAtLeast(1).toFloat()
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    currentOnValueChange((offset.x / width).coerceIn(0f, 1f))
                    currentOnValueChangeFinished()
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                var dragFraction = clampedValue
                detectHorizontalDragGestures(
                    onDragStart = { startOffset ->
                        dragging = true
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val width = size.width.coerceAtLeast(1).toFloat()
                        dragFraction = (startOffset.x / width).coerceIn(0f, 1f)
                        currentOnValueChange(dragFraction)
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        val width = size.width.coerceAtLeast(1).toFloat()
                        dragFraction = (dragFraction + dragAmount / width).coerceIn(0f, 1f)
                        currentOnValueChange(dragFraction)
                    },
                    onDragEnd = {
                        dragging = false
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentOnValueChangeFinished()
                    },
                    onDragCancel = {
                        dragging = false
                        currentOnValueChangeFinished()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
        ) {
            val thumbRadius = 7.dp.toPx() * thumbScale
            val usableWidth = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
            val centerY = size.height / 2f
            val trackHeight = if (dragging) 6.dp.toPx() else 4.5.dp.toPx()
            val startX = thumbRadius
            val endX = size.width - thumbRadius
            val thumbX = startX + usableWidth * clampedValue

            drawLine(
                color = unplayedColor,
                start = Offset(startX, centerY),
                end = Offset(endX, centerY),
                strokeWidth = trackHeight,
                cap = StrokeCap.Round,
            )
            if (clampedValue > 0f) {
                drawLine(
                    color = playedColor,
                    start = Offset(startX, centerY),
                    end = Offset(thumbX, centerY),
                    strokeWidth = trackHeight,
                    cap = StrokeCap.Round,
                )
            }
            if (enabled) {
                drawCircle(
                    color = IsleColors.onAccent,
                    radius = thumbRadius,
                    center = Offset(thumbX, centerY),
                )
                drawCircle(
                    color = IsleColors.accent,
                    radius = thumbRadius,
                    center = Offset(thumbX, centerY),
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }
        }

        if (dragging && enabled && previewText != null && trackWidthPx > 0) {
            val thumbPadPx = with(density) { 8.dp.toPx() }
            val usablePx = (trackWidthPx - thumbPadPx * 2f).coerceAtLeast(1f)
            val thumbCenterPx = thumbPadPx + usablePx * clampedValue
            val clampedX = (thumbCenterPx - bubbleWidthPx / 2f)
                .roundToInt()
                .coerceIn(0, (trackWidthPx - bubbleWidthPx).coerceAtLeast(0))
            val yOffsetPx = -with(density) { 38.dp.roundToPx() }
            Surface(
                shape = CircleShape,
                color = IsleColors.surfaceStrong,
                border = BorderStroke(0.75.dp, IsleColors.border),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .onSizeChanged { bubbleWidthPx = it.width }
                    .offset { IntOffset(clampedX, yOffsetPx) },
            ) {
                Text(
                    text = previewText,
                    style = IsleTypography.tabularTime,
                    color = IsleColors.textPrimary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun IsleSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    semanticsName: String,
    stateDescription: String,
    onValueChangeFinished: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    val motionAllowed = LocalMotionEnabled.current
    var wasPressed by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (pressed && !wasPressed && enabled) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        wasPressed = pressed
    }

    val activeColor = if (enabled) IsleColors.accentInteractive else IsleColors.textSecondary.copy(alpha = 0.35f)
    val inactiveColor = if (enabled) IsleColors.sliderInactiveTrack else IsleColors.sliderInactiveTrack.copy(alpha = 0.45f)
    val thumbScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 1f else 0.76f,
        animationSpec = if (motionAllowed) {
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
        } else {
            snap()
        },
        label = "slider-thumb-scale",
    )

    val colors = SliderDefaults.colors(
        thumbColor = activeColor,
        activeTrackColor = activeColor,
        inactiveTrackColor = inactiveColor,
    )
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = {
            if (enabled) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onValueChangeFinished()
        },
        enabled = enabled,
        colors = colors,
        interactionSource = interactionSource,
        thumb = {
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .graphicsLayer {
                            scaleX = thumbScale
                            scaleY = thumbScale
                        }
                        .clip(CircleShape)
                        .background(activeColor),
                )
            }
        },
        track = { sliderState ->
            val range = (sliderState.valueRange.endInclusive - sliderState.valueRange.start).takeIf { it > 0f } ?: 1f
            val fraction = ((sliderState.value - sliderState.valueRange.start) / range).coerceIn(0f, 1f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
            ) {
                val centerY = size.height / 2f
                val stroke = size.height
                drawLine(
                    color = inactiveColor,
                    start = Offset(0f, centerY),
                    end = Offset(size.width, centerY),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                if (fraction > 0f) {
                    drawLine(
                        color = activeColor,
                        start = Offset(0f, centerY),
                        end = Offset(size.width * fraction, centerY),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
        },
        modifier = modifier.semantics {
            contentDescription = semanticsName
            this.stateDescription = stateDescription
        },
    )
}

@Composable
fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RectangleShape,
) {
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .clip(shape)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(it)
                },
            )
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.clearAndSetSemantics {},
            colors = SwitchDefaults.colors(
                checkedThumbColor = IsleColors.switchThumbOn,
                checkedTrackColor = IsleColors.accent,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = IsleColors.switchThumbOff,
                uncheckedTrackColor = IsleColors.switchTrackOff,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
fun TrackThumbnail(
    artworkUrl: String?,
    showArtwork: Boolean,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 12.dp,
    borderColor: Color = IsleColors.subtleBorder,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    onBitmapLoaded: ((Boolean) -> Unit)? = null,
    placeholder: @Composable () -> Unit,
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = artworkUrl, key2 = showArtwork) {
        value = if (showArtwork && !artworkUrl.isNullOrBlank()) ArtworkLoader.load(artworkUrl, maxDimPx = 160) else null
    }
    LaunchedEffect(bitmap, onBitmapLoaded) {
        onBitmapLoaded?.invoke(bitmap != null)
    }
    Surface(
        shape = RoundedCornerShape(cornerRadius),
        color = containerColor,
        border = BorderStroke(0.5.dp, borderColor),
        modifier = modifier,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                placeholder()
            }
        }
    }
}

@Composable
fun TrackArtworkCard(
    playing: Boolean,
    sourceLabel: String?,
    modifier: Modifier = Modifier,
    artworkUrl: String? = null,
    showArtwork: Boolean = true,
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = artworkUrl, key2 = showArtwork) {
        value = if (showArtwork && !artworkUrl.isNullOrBlank()) ArtworkLoader.load(artworkUrl, maxDimPx = 512) else null
    }
    val motionAllowed = LocalMotionEnabled.current
    val transition = rememberInfiniteTransition(label = "artwork-motion")
    val spin = if (playing && motionAllowed && bitmap == null) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(22_000, easing = LinearEasing)),
            label = "vinyl-angle",
        )
    } else null
    val wavePhase = if (playing && motionAllowed && bitmap == null) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(2_800, easing = LinearEasing)),
            label = "wave-phase",
        )
    } else null

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = IsleColors.vinylCanvas,
        border = BorderStroke(0.75.dp, IsleColors.subtleBorder),
    ) {
        Box(Modifier.fillMaxSize()) {
            val loaded = bitmap
            if (loaded != null) {
                Image(
                    bitmap = loaded.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Canvas(Modifier.fillMaxSize()) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val maxRadius = size.minDimension * 0.36f

                    drawCircle(
                        color = IsleColors.vinylDisc,
                        radius = maxRadius,
                        center = center,
                    )

                    rotate(spin?.value ?: 0f, pivot = center) {
                        listOf(0.88f, 0.74f, 0.60f, 0.46f).forEach { factor ->
                            drawCircle(
                                color = IsleColors.vinylGroove,
                                radius = maxRadius * factor,
                                center = center,
                                style = Stroke(width = 1.dp.toPx()),
                            )
                        }
                        listOf(-40f, 140f).forEach { start ->
                            val arcRadius = maxRadius * 0.78f
                            drawArc(
                                color = if (playing) IsleColors.vinylHighlightActive else IsleColors.vinylHighlightIdle,
                                startAngle = start,
                                sweepAngle = 55f,
                                useCenter = false,
                                topLeft = Offset(center.x - arcRadius, center.y - arcRadius),
                                size = Size(arcRadius * 2f, arcRadius * 2f),
                                style = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }

                    val labelRadius = maxRadius * 0.34f
                    drawCircle(
                        color = IsleColors.vinylLabel,
                        radius = labelRadius,
                        center = center,
                    )
                    drawCircle(
                        color = IsleColors.accentSubtleBorder,
                        radius = labelRadius,
                        center = center,
                        style = Stroke(width = 1.dp.toPx()),
                    )

                    val barCount = 5
                    val barSpacing = 4.5.dp.toPx()
                    val barWidth = 2.dp.toPx()
                    val totalWidth = (barCount - 1) * barSpacing
                    val phase = wavePhase?.value ?: 0.7f
                    val maxHalfHeight = labelRadius * 0.34f
                    for (i in 0 until barCount) {
                        val x = center.x - totalWidth / 2f + i * barSpacing
                        val amp = if (playing) {
                            0.35f + 0.65f * ((sin(phase + i * 0.9f) + 1f) / 2f)
                        } else {
                            listOf(0.32f, 0.58f, 0.82f, 0.52f, 0.36f)[i]
                        }
                        val half = maxHalfHeight * amp
                        drawLine(
                            color = IsleColors.onAccentSurface.copy(alpha = if (playing) 0.95f else 0.65f),
                            start = Offset(x, center.y - half),
                            end = Offset(x, center.y + half),
                            strokeWidth = barWidth,
                            cap = StrokeCap.Round,
                        )
                    }

                    drawCircle(
                        color = IsleColors.accentMuted,
                        radius = 3.dp.toPx(),
                        center = center,
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }
            }

            if (sourceLabel != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(12.dp),
                    shape = CircleShape,
                    color = IsleColors.badgeScrim,
                ) {
                    Text(
                        text = sourceLabel,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = IsleColors.textPrimary,
                    )
                }
            }
        }
    }
}

@Composable
fun EqualizerBars(
    modifier: Modifier = Modifier,
    playing: Boolean,
    color: Color = IsleColors.accentInteractive,
) {
    val motionAllowed = LocalMotionEnabled.current
    val heights = if (playing && motionAllowed) {
        val transition = rememberInfiniteTransition(label = "equalizer")
        listOf(0.32f, 0.48f, 0.24f).mapIndexed { index, low ->
            transition.animateFloat(
                initialValue = low,
                targetValue = 0.88f,
                animationSpec = infiniteRepeatable(
                    tween(420 + index * 100, easing = FastOutSlowInEasing),
                    RepeatMode.Reverse,
                ),
                label = "equalizer-bar-$index",
            )
        }
    } else null

    Canvas(modifier.size(width = 18.dp, height = 18.dp)) {
        val barWidth = size.width / 5.5f
        listOf(0.42f, 0.80f, 0.58f).forEachIndexed { index, fallback ->
            val x = barWidth * (index * 2 + 0.75f)
            val fraction = heights?.get(index)?.value ?: fallback
            drawLine(color, Offset(x, size.height * (1 - fraction)), Offset(x, size.height), barWidth, cap = StrokeCap.Round)
        }
    }
}

internal val LocalMotionEnabled = compositionLocalOf { true }

@Composable
internal fun rememberMotionEnabled(): Boolean {
    val context = LocalContext.current
    var enabled by remember(context) {
        mutableStateOf(Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f)
    }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
            }
        }
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    return enabled
}

@Composable
fun StatusCard(
    title: String,
    message: String,
    error: Boolean,
    modifier: Modifier = Modifier,
    detail: String? = null,
    actions: @Composable () -> Unit = {},
) {
    val container = if (error) MaterialTheme.colorScheme.errorContainer else IsleColors.surface
    val titleColor = if (error) MaterialTheme.colorScheme.onErrorContainer else IsleColors.textPrimary
    val bodyColor = if (error) MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.88f) else IsleColors.textSecondary
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = container,
        shape = RoundedCornerShape(18.dp),
        border = if (error) BorderStroke(0.75.dp, IsleColors.errorBorder) else null,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = titleColor)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = bodyColor)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = bodyColor.copy(alpha = 0.8f))
            }
            actions()
        }
    }
}

@Composable
fun TrackRow(
    @Suppress("UNUSED_PARAMETER") index: Int,
    title: String,
    artist: String?,
    duration: String,
    modifier: Modifier = Modifier,
    artworkUrl: String? = null,
    showArtwork: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .padding(horizontal = 4.dp, vertical = IsleSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(IsleSpacing.md),
    ) {
        TrackThumbnail(
            artworkUrl = artworkUrl,
            showArtwork = showArtwork,
            modifier = Modifier.size(44.dp),
            cornerRadius = 10.dp,
            borderColor = IsleColors.subtleBorder,
            containerColor = IsleColors.recessed,
        ) {
            Icon(
                painterResource(R.drawable.ic_music_note),
                contentDescription = null,
                tint = IsleColors.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                cleanDisplayTitle(title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            cleanDisplayArtist(artist)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            duration,
            style = IsleTypography.tabularDuration,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun SectionCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = IsleColors.surface,
        shape = RoundedCornerShape(18.dp),
    ) {
        Box(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
fun IsleTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentColor: Color = IsleColors.accentMuted,
    content: @Composable RowScope.() -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.defaultMinSize(minHeight = IsleSpacing.minTouchTarget),
        colors = ButtonDefaults.textButtonColors(
            contentColor = contentColor,
            disabledContentColor = IsleColors.textSecondary.copy(alpha = 0.45f),
        ),
        content = content,
    )
}

@Composable
fun IsleConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    cancelLabel: String,
    destructive: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = IsleColors.surfaceStrong,
        titleContentColor = IsleColors.textPrimary,
        textContentColor = IsleColors.textSecondary,
        shape = RoundedCornerShape(20.dp),
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            IsleTextButton(
                onClick = onConfirm,
                contentColor = if (destructive) MaterialTheme.colorScheme.error else IsleColors.accentMuted,
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            IsleTextButton(
                onClick = onDismiss,
                contentColor = IsleColors.textSecondary,
            ) {
                Text(cancelLabel)
            }
        },
    )
}

@Composable
fun SkeletonTrackRow(modifier: Modifier = Modifier) {
    val motionAllowed = LocalMotionEnabled.current
    val pulse = if (motionAllowed) {
        val transition = rememberInfiniteTransition(label = "skeleton-pulse")
        transition.animateFloat(
            initialValue = 0.45f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "skeleton-alpha",
        ).value
    } else {
        0.65f
    }
    val placeholderColor = IsleColors.surfaceStrong.copy(alpha = pulse)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(placeholderColor),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .fillMaxWidth(0.72f)
                    .height(14.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(placeholderColor),
            )
            Box(
                Modifier
                    .fillMaxWidth(0.45f)
                    .height(11.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(placeholderColor),
            )
        }
        Box(
            Modifier
                .width(34.dp)
                .height(12.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(placeholderColor),
        )
    }
}

internal fun trackSourceLabel(originalUrl: String): String? {
    val host = runCatching { Uri.parse(originalUrl).host?.lowercase() }.getOrNull().orEmpty()
    return when {
        host.contains("youtube") || host == "youtu.be" -> "YouTube"
        host.contains("spotify") -> "Spotify"
        host.isNotBlank() -> host.removePrefix("www.")
        else -> null
    }
}
