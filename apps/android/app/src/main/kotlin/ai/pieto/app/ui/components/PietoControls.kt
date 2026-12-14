package ai.pieto.app.ui.components

import ai.pieto.app.ui.theme.LocalPietoColors
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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

@Composable
fun BubbleContextMenuOverlay(
    onCopy: () -> Unit,
    onReply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(c.surfaceElevated)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onCopy() }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PietoIcon(IconKind.Copy, tint = c.textPrimary, size = 18.dp)
                Text("复制", color = c.textPrimary, fontSize = 11.5.sp)
            }
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onReply() }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PietoIcon(IconKind.Reply, tint = c.textPrimary, size = 18.dp)
                Text("回复", color = c.textPrimary, fontSize = 11.5.sp)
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
fun FloatingToast(message: String) {
    val c = LocalPietoColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(top = 56.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(c.aiBubble)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(text = message, color = c.textPrimary, fontSize = 12.sp)
        }
    }
}
