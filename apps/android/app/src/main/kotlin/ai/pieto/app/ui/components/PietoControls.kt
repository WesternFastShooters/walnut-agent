package ai.pieto.app.ui.components

import ai.pieto.app.i18n.LocalPietoStrings

import ai.pieto.app.ui.theme.LocalPietoColors
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
fun HairlineDivider(modifier: Modifier = Modifier) {
    val c = LocalPietoColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(0.8.dp)
            .background(c.hairline),
    )
}

@Composable
fun DotToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalPietoColors.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) c.accent.primary else c.surfaceElevated,
        animationSpec = tween(180),
        label = "toggle_track",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 19.dp else 0.dp,
        animationSpec = tween(180),
        label = "toggle_thumb",
    )
    Box(
        modifier = modifier
            .size(width = 46.dp, height = 27.dp)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onCheckedChange(!checked) }
            .padding(2.dp),
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(23.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

@Composable
fun TonalGroupCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalPietoColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(c.surfaceCard),
        content = content,
    )
}

@Composable
fun SectionLabel(text: String) {
    val c = LocalPietoColors.current
    Text(
        text = text,
        color = c.textMuted,
        fontSize = 11.5.sp,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Composable
fun SubpageTopBar(
    title: String,
    trailingText: String? = null,
    onBack: () -> Unit,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    val c = LocalPietoColors.current
    Column(modifier = Modifier.fillMaxWidth().background(c.background).statusBarsPadding()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onBack() }
                    .padding(end = 10.dp, top = 4.dp, bottom = 4.dp),
            ) {
                PietoIcon(IconKind.ChevronLeft, tint = c.textSecondary, size = 20.dp)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = title,
                    color = c.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (trailingAction != null) {
                trailingAction()
            } else if (trailingText != null) {
                Text(
                    text = trailingText,
                    color = c.textMuted,
                    fontSize = 11.5.sp,
                )
            }
        }
        HairlineDivider()
    }
}

data class BubbleContextAction(
    val icon: IconKind,
    val label: String,
    val tint: Color? = null,
    val dividerBefore: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
fun BubbleContextMenuOverlay(
    anchorBounds: Rect?,
    touchOffset: Offset?,
    alignEnd: Boolean,
    actions: List<BubbleContextAction>,
    onDismiss: () -> Unit,
    topInset: Dp = 0.dp,
    bottomInset: Dp = 0.dp,
) {
    if (actions.isEmpty()) return
    val c = LocalPietoColors.current
    val density = LocalDensity.current
    val safeDrawing = WindowInsets.safeDrawing
    val safeTopPx = safeDrawing.getTop(density) + with(density) { 10.dp.roundToPx() }
    val safeBottomPx = safeDrawing.getBottom(density) + with(density) { 10.dp.roundToPx() }
    val edgeMarginPx = with(density) { 12.dp.roundToPx() }
    val fingerGapPx = with(density) { 14.dp.roundToPx() }
    var overlayRootOffset by remember { mutableStateOf(Offset.Zero) }
    val appear = remember { Animatable(0f) }

    LaunchedEffect(anchorBounds, touchOffset, actions.size) {
        appear.snapTo(0f)
        appear.animateTo(1f, tween(130, easing = FastOutSlowInEasing))
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { overlayRootOffset = it.positionInRoot() }
            .background(Color.Black.copy(alpha = (if (c.isDark) 0.22f else 0.14f) * appear.value))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.TopStart,
    ) {
        Column(
            modifier = Modifier
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                    val containerW = constraints.maxWidth
                    val containerH = constraints.maxHeight
                    val menuW = placeable.width
                    val menuH = placeable.height
                    val maxX = (containerW - edgeMarginPx - menuW).coerceAtLeast(edgeMarginPx)
                    val minY = safeTopPx + with(density) { topInset.roundToPx() }
                    val maxBottomY = containerH - safeBottomPx - with(density) { bottomInset.roundToPx() }
                    val maxY = (maxBottomY - menuH).coerceAtLeast(minY)

                    val (x, y) = when {
                        touchOffset != null -> {
                            val localX = touchOffset.x - overlayRootOffset.x
                            val localY = touchOffset.y - overlayRootOffset.y
                            val clampedX = (localX - menuW / 2f).roundToInt().coerceIn(edgeMarginPx, maxX)
                            val aboveY = (localY - menuH - fingerGapPx).roundToInt()
                            val belowY = (localY + fingerGapPx).roundToInt()
                            val chosenY = when {
                                aboveY >= minY -> aboveY
                                belowY + menuH <= maxBottomY -> belowY
                                else -> {
                                    // Neither side fits: place on the roomier side and keep it inside bounds.
                                    val spaceAbove = localY - fingerGapPx - minY
                                    val spaceBelow = maxBottomY - (localY + fingerGapPx)
                                    if (spaceAbove >= spaceBelow) aboveY.coerceIn(minY, maxY)
                                    else belowY.coerceIn(minY, maxY)
                                }
                            }
                            clampedX to chosenY
                        }
                        anchorBounds != null -> {
                            val localLeft = anchorBounds.left - overlayRootOffset.x
                            val localRight = anchorBounds.right - overlayRootOffset.x
                            val localTop = anchorBounds.top - overlayRootOffset.y
                            val localBottom = anchorBounds.bottom - overlayRootOffset.y
                            val desiredX = if (alignEnd) {
                                (localRight - menuW).roundToInt()
                            } else {
                                localLeft.roundToInt()
                            }
                            val clampedX = desiredX.coerceIn(edgeMarginPx, maxX)
                            val aboveY = (localTop - menuH - fingerGapPx).roundToInt()
                            val belowY = (localBottom + fingerGapPx).roundToInt()
                            val chosenY = when {
                                aboveY >= minY -> aboveY
                                belowY + menuH <= maxBottomY -> belowY
                                else -> {
                                    val visibleTop = localTop.coerceAtLeast(minY.toFloat())
                                    val visibleBottom = localBottom.coerceAtMost(maxBottomY.toFloat())
                                    ((visibleTop + visibleBottom) / 2f - menuH / 2f).roundToInt().coerceIn(minY, maxY)
                                }
                            }
                            clampedX to chosenY
                        }
                        else -> ((containerW - menuW) / 2) to ((minY + maxY) / 2)
                    }
                    layout(containerW, containerH) {
                        placeable.place(x, y)
                    }
                }
                .graphicsLayer {
                    val s = 0.94f + 0.06f * appear.value
                    scaleX = s
                    scaleY = s
                    alpha = appear.value
                }
                .width(160.dp)
                .shadow(12.dp, RoundedCornerShape(14.dp))
                .clip(RoundedCornerShape(14.dp))
                .background(c.surfaceElevated)
                .border(0.6.dp, c.hairlineStrong, RoundedCornerShape(14.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(vertical = 4.dp),
        ) {
            actions.forEach { action ->
                if (action.dividerBefore) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 3.dp)
                            .height(0.5.dp)
                            .background(c.hairlineStrong),
                    )
                }
                val itemColor = action.tint ?: c.textPrimary
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { action.onClick() }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    PietoIcon(
                        kind = action.icon,
                        tint = itemColor,
                        size = 16.dp,
                        strokeWidth = 1.65.dp,
                    )
                    Text(
                        text = action.label,
                        color = itemColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
fun SelectTextOverlay(
    onCopyAll: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val c = LocalPietoColors.current
    val s = LocalPietoStrings.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surfaceCard)
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    PietoIcon(IconKind.Close, tint = c.textPrimary, size = 16.dp)
                }
                Column {
                    Text(
                        text = s.selectText,
                        color = c.textPrimary,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = s.selectTextHint,
                        color = c.textMuted,
                        fontSize = 11.5.sp,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(c.surfaceElevated)
                    .border(0.6.dp, c.hairlineStrong, CircleShape)
                    .clickable { onCopyAll() }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                PietoIcon(IconKind.Copy, tint = c.textPrimary, size = 14.dp)
                Text(
                    text = s.copyAll,
                    color = c.textPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        HairlineDivider()
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            SelectionContainer {
                content()
            }
        }
    }
}

@Composable
fun PietoTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 14.sp,
    lineHeight: TextUnit = 20.sp,
    textColor: Color = Color.Unspecified,
    fontWeight: FontWeight = FontWeight.Normal,
    textDecoration: TextDecoration = TextDecoration.None,
    placeholderColor: Color? = null,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    onFocused: (() -> Unit)? = null,
) {
    val c = LocalPietoColors.current
    val resolvedTextColor = if (textColor == Color.Unspecified) c.textPrimary else textColor
    var focused by remember { mutableStateOf(false) }
    val style = TextStyle(
        color = resolvedTextColor,
        fontSize = fontSize,
        lineHeight = lineHeight,
        fontWeight = fontWeight,
        textDecoration = textDecoration,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        textStyle = style,
        cursorBrush = SolidColor(c.accent.light),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        modifier = modifier.onFocusChanged { fs ->
            focused = fs.isFocused
            if (fs.isFocused) onFocused?.invoke()
        },
        decorationBox = { innerTextField ->
            Box(
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty() && !focused) {
                    Text(
                        text = placeholder,
                        style = style.copy(color = placeholderColor ?: c.textMuted),
                        maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
fun FloatingToast(message: String, isError: Boolean = false) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(top = 56.dp, start = 20.dp, end = 20.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(if (isError && c.isDark) Color(0xFF2B1B1D) else c.aiBubble)
                .then(
                    if (isError) Modifier.border(1.dp, c.danger.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                    else Modifier,
                )
                .padding(horizontal = 16.dp, vertical = 9.dp),
        ) {
            Text(
                text = message,
                color = if (isError) c.danger else c.textPrimary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
