package ai.walnut.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Signature Dual-Arc OLED Brand Icon for Walnut Agent (核桃 Agent) */
@Composable
fun WalnutLogoIcon(
    size: Dp = 40.dp,
    cornerRadius: Dp = 11.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius)),
    ) {
        val w = this.size.width
        val h = this.size.height
        val s = w / 120f

        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFF171A21), Color(0xFF0A0A0D), Color(0xFF040406)),
                center = Offset(w * 0.28f, h * 0.22f),
                radius = w * 0.85f,
            ),
        )

        // Outer arc centered at (60, 60), radius 31
        val outerR = 31f * s
        drawArc(
            brush = Brush.linearGradient(
                colors = listOf(Color.White, Color(0xFFB9C1CE), Color(0xFF535B68)),
                start = Offset(0f, 0f),
                end = Offset(w, h),
            ),
            startAngle = 52f,
            sweepAngle = 256f,
            useCenter = false,
            topLeft = Offset(60f * s - outerR, 60f * s - outerR),
            size = Size(outerR * 2, outerR * 2),
            style = Stroke(width = 6.4f * s, cap = StrokeCap.Round),
        )

        // Inner arc centered at (60, 60), radius 19
        val innerR = 19f * s
        drawArc(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFFDCEAFF), Color(0xFF8FB1DC), Color(0xFF4F6E96)),
                start = Offset(w, 0f),
                end = Offset(0f, h),
            ),
            startAngle = -115f,
            sweepAngle = 230f,
            useCenter = false,
            topLeft = Offset(60f * s - innerR, 60f * s - innerR),
            size = Size(innerR * 2, innerR * 2),
            style = Stroke(width = 6.4f * s, cap = StrokeCap.Round),
        )

        drawCircle(
            color = Color(0xFFE6F0FF),
            radius = 3.4f * s,
            center = Offset(59f * s, 60f * s),
        )
    }
}

enum class IconKind {
    Menu,
    Plus,
    SendUp,
    Camera,
    Album,
    FileClip,
    Eye,
    EyeOff,
    Mic,
    MicOff,
    Volume,
    VolumeOff,
    Search,
    Close,
    ChevronLeft,
    ChevronRight,
    Settings,
    Refresh,
    Phone,
    Link,
    Brain,
    User,
    Globe,
    Bell,
    Download,
    Share,
    Shield,
    Book,
    Copy,
    Reply,
    SelectText,
    Trash,
    Check,
    ChatBubble,
    Checklist,
    SummaryNote,
    Layers,
    Calendar,
    Briefcase,
    Home,
    Pin,
    Dot,
    Grid,
    Clock,
    Keyboard,
}

@Composable
fun WalnutIcon(
    kind: IconKind,
    tint: Color,
    size: Dp = 20.dp,
    strokeWidth: Dp = 1.8.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val st = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            IconKind.Menu -> {
                drawLine(tint, Offset(5f * u, 9f * u), Offset(19f * u, 9f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(5f * u, 15f * u), Offset(14f * u, 15f * u), st.width, StrokeCap.Round)
            }
            IconKind.Plus -> {
                drawLine(tint, Offset(12f * u, 5f * u), Offset(12f * u, 19f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(5f * u, 12f * u), Offset(19f * u, 12f * u), st.width, StrokeCap.Round)
            }
            IconKind.SendUp -> {
                drawLine(tint, Offset(12f * u, 19f * u), Offset(12f * u, 5f * u), st.width, StrokeCap.Round)
                val p = Path().apply {
                    moveTo(5f * u, 12f * u)
                    lineTo(12f * u, 5f * u)
                    lineTo(19f * u, 12f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Camera -> {
                val p = Path().apply {
                    moveTo(4f * u, 7f * u)
                    lineTo(7f * u, 7f * u)
                    lineTo(9.5f * u, 4f * u)
                    lineTo(14.5f * u, 4f * u)
                    lineTo(17f * u, 7f * u)
                    lineTo(20f * u, 7f * u)
                    lineTo(22f * u, 9f * u)
                    lineTo(22f * u, 18f * u)
                    lineTo(20f * u, 20f * u)
                    lineTo(4f * u, 20f * u)
                    lineTo(2f * u, 18f * u)
                    lineTo(2f * u, 9f * u)
                    close()
                }
                drawPath(p, tint, style = st)
                drawCircle(tint, 3.2f * u, Offset(12f * u, 13f * u), style = st)
            }
            IconKind.Album -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(3f * u, 3f * u),
                    size = Size(18f * u, 18f * u),
                    cornerRadius = CornerRadius(3f * u, 3f * u),
                    style = st,
                )
                drawCircle(tint, 1.6f * u, Offset(9f * u, 9f * u), style = st)
                val p = Path().apply {
                    moveTo(5f * u, 20f * u)
                    lineTo(15f * u, 10.5f * u)
                    lineTo(21f * u, 16f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.FileClip -> {
                val p = Path().apply {
                    moveTo(18f * u, 11f * u)
                    lineTo(10.5f * u, 18.5f * u)
                    cubicTo(8.5f * u, 20.5f * u, 5.5f * u, 20.5f * u, 3.8f * u, 18.8f * u)
                    cubicTo(2.1f * u, 17.1f * u, 2.1f * u, 14.1f * u, 4.1f * u, 12.1f * u)
                    lineTo(13f * u, 3.5f * u)
                    cubicTo(14.5f * u, 2f * u, 17f * u, 2f * u, 18.5f * u, 3.5f * u)
                    cubicTo(20f * u, 5f * u, 20f * u, 7.5f * u, 18.5f * u, 9f * u)
                    lineTo(10f * u, 17.2f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Eye, IconKind.EyeOff -> {
                val p = Path().apply {
                    moveTo(2f * u, 12f * u)
                    cubicTo(5f * u, 6f * u, 9f * u, 5f * u, 12f * u, 5f * u)
                    cubicTo(15f * u, 5f * u, 19f * u, 6f * u, 22f * u, 12f * u)
                    cubicTo(19f * u, 18f * u, 15f * u, 19f * u, 12f * u, 19f * u)
                    cubicTo(9f * u, 19f * u, 5f * u, 18f * u, 2f * u, 12f * u)
                }
                drawPath(p, tint, style = st)
                drawCircle(tint, 3f * u, Offset(12f * u, 12f * u), style = st)
                if (kind == IconKind.EyeOff) {
                    drawLine(tint, Offset(3f * u, 3f * u), Offset(21f * u, 21f * u), st.width, StrokeCap.Round)
                }
            }
            IconKind.Mic, IconKind.MicOff -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(9f * u, 2.5f * u),
                    size = Size(6f * u, 11.5f * u),
                    cornerRadius = CornerRadius(3f * u, 3f * u),
                    style = st,
                )
                drawArc(
                    tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(5f * u, 5f * u),
                    size = Size(14f * u, 13f * u),
                    style = st,
                )
                drawLine(tint, Offset(12f * u, 18f * u), Offset(12f * u, 21.5f * u), st.width, StrokeCap.Round)
                if (kind == IconKind.MicOff) {
                    drawLine(tint, Offset(3f * u, 3f * u), Offset(21f * u, 21f * u), st.width, StrokeCap.Round)
                }
            }
            IconKind.Volume, IconKind.VolumeOff -> {
                val p = Path().apply {
                    moveTo(11f * u, 5f * u)
                    lineTo(6f * u, 9f * u)
                    lineTo(2.5f * u, 9f * u)
                    lineTo(2.5f * u, 15f * u)
                    lineTo(6f * u, 15f * u)
                    lineTo(11f * u, 19f * u)
                    close()
                }
                drawPath(p, tint, style = st)
                if (kind == IconKind.Volume) {
                    drawArc(tint, -45f, 90f, false, Offset(11f * u, 8f * u), Size(7f * u, 8f * u), style = st)
                    drawArc(tint, -45f, 90f, false, Offset(12f * u, 5.5f * u), Size(10f * u, 13f * u), style = st)
                } else {
                    drawLine(tint, Offset(16f * u, 9f * u), Offset(21.5f * u, 15f * u), st.width, StrokeCap.Round)
                    drawLine(tint, Offset(21.5f * u, 9f * u), Offset(16f * u, 15f * u), st.width, StrokeCap.Round)
                }
            }
            IconKind.Search -> {
                drawCircle(tint, 7.5f * u, Offset(10.5f * u, 10.5f * u), style = st)
                drawLine(tint, Offset(16.2f * u, 16.2f * u), Offset(21f * u, 21f * u), st.width, StrokeCap.Round)
            }
            IconKind.Close -> {
                drawLine(tint, Offset(6f * u, 6f * u), Offset(18f * u, 18f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(18f * u, 6f * u), Offset(6f * u, 18f * u), st.width, StrokeCap.Round)
            }
            IconKind.ChevronLeft -> {
                val p = Path().apply {
                    moveTo(15f * u, 6f * u)
                    lineTo(9f * u, 12f * u)
                    lineTo(15f * u, 18f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.ChevronRight -> {
                val p = Path().apply {
                    moveTo(9f * u, 6f * u)
                    lineTo(15f * u, 12f * u)
                    lineTo(9f * u, 18f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Settings -> {
                drawCircle(tint, 3.2f * u, Offset(12f * u, 12f * u), style = st)
                drawCircle(tint, 7.5f * u, Offset(12f * u, 12f * u), style = st)
                for (deg in 0 until 360 step 45) {
                    val rad = Math.toRadians(deg.toDouble())
                    val x1 = (12 + 7.5 * kotlin.math.cos(rad)).toFloat() * u
                    val y1 = (12 + 7.5 * kotlin.math.sin(rad)).toFloat() * u
                    val x2 = (12 + 10.2 * kotlin.math.cos(rad)).toFloat() * u
                    val y2 = (12 + 10.2 * kotlin.math.sin(rad)).toFloat() * u
                    drawLine(tint, Offset(x1, y1), Offset(x2, y2), st.width, StrokeCap.Round)
                }
            }
            IconKind.Refresh -> {
                drawArc(tint, -40f, 290f, false, Offset(3.5f * u, 3.5f * u), Size(17f * u, 17f * u), style = st)
                val p = Path().apply {
                    moveTo(20.5f * u, 4f * u)
                    lineTo(20.5f * u, 9.5f * u)
                    lineTo(15f * u, 9.5f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Phone -> {
                drawRoundRect(tint, Offset(5.5f * u, 2.5f * u), Size(13f * u, 19f * u), CornerRadius(2.5f * u, 2.5f * u), style = st)
                drawCircle(tint, 1f * u, Offset(12f * u, 18f * u))
            }
            IconKind.Link -> {
                drawRoundRect(tint, Offset(3f * u, 8.5f * u), Size(10f * u, 7f * u), CornerRadius(3.5f * u, 3.5f * u), style = st)
                drawRoundRect(tint, Offset(11f * u, 8.5f * u), Size(10f * u, 7f * u), CornerRadius(3.5f * u, 3.5f * u), style = st)
            }
            IconKind.Brain -> {
                drawCircle(tint, 4.2f * u, Offset(8.5f * u, 9.5f * u), style = st)
                drawCircle(tint, 4.2f * u, Offset(15.5f * u, 9.5f * u), style = st)
                drawCircle(tint, 4.2f * u, Offset(9f * u, 14.8f * u), style = st)
                drawCircle(tint, 4.2f * u, Offset(15f * u, 14.8f * u), style = st)
            }
            IconKind.User -> {
                drawCircle(tint, 4f * u, Offset(12f * u, 8f * u), style = st)
                drawArc(tint, 180f, 180f, false, Offset(5f * u, 14f * u), Size(14f * u, 12f * u), style = st)
            }
            IconKind.Globe -> {
                drawCircle(tint, 9f * u, Offset(12f * u, 12f * u), style = st)
                drawLine(tint, Offset(3f * u, 12f * u), Offset(21f * u, 12f * u), st.width)
                drawOval(tint, Offset(8f * u, 3f * u), Size(8f * u, 18f * u), style = st)
            }
            IconKind.Bell -> {
                drawArc(tint, 180f, 180f, false, Offset(6f * u, 4f * u), Size(12f * u, 12f * u), style = st)
                drawLine(tint, Offset(6f * u, 10f * u), Offset(4f * u, 17f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(18f * u, 10f * u), Offset(20f * u, 17f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(4f * u, 17f * u), Offset(20f * u, 17f * u), st.width, StrokeCap.Round)
                drawArc(tint, 0f, 180f, false, Offset(10f * u, 18.5f * u), Size(4f * u, 3f * u), style = st)
            }
            IconKind.Download -> {
                drawLine(tint, Offset(12f * u, 3f * u), Offset(12f * u, 15f * u), st.width, StrokeCap.Round)
                val p = Path().apply {
                    moveTo(7.5f * u, 10.5f * u)
                    lineTo(12f * u, 15f * u)
                    lineTo(16.5f * u, 10.5f * u)
                }
                drawPath(p, tint, style = st)
                val tray = Path().apply {
                    moveTo(3.5f * u, 16f * u)
                    lineTo(3.5f * u, 19.5f * u)
                    lineTo(20.5f * u, 19.5f * u)
                    lineTo(20.5f * u, 16f * u)
                }
                drawPath(tray, tint, style = st)
            }
            IconKind.Share -> {
                // 上箭头出盒：iOS / Claude 风格分享
                drawLine(tint, Offset(12f * u, 3.5f * u), Offset(12f * u, 14.5f * u), st.width, StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(8f * u, 7.5f * u)
                    lineTo(12f * u, 3.5f * u)
                    lineTo(16f * u, 7.5f * u)
                }
                drawPath(arrow, tint, style = st)
                val box = Path().apply {
                    moveTo(8.5f * u, 10.5f * u)
                    lineTo(5.5f * u, 10.5f * u)
                    lineTo(5.5f * u, 20.5f * u)
                    lineTo(18.5f * u, 20.5f * u)
                    lineTo(18.5f * u, 10.5f * u)
                    lineTo(15.5f * u, 10.5f * u)
                }
                drawPath(box, tint, style = st)
            }
            IconKind.Shield -> {
                val p = Path().apply {
                    moveTo(12f * u, 2.5f * u)
                    lineTo(19.5f * u, 5.5f * u)
                    lineTo(19.5f * u, 12f * u)
                    cubicTo(19.5f * u, 16.8f * u, 15.5f * u, 19.8f * u, 12f * u, 21.5f * u)
                    cubicTo(8.5f * u, 19.8f * u, 4.5f * u, 16.8f * u, 4.5f * u, 12f * u)
                    lineTo(4.5f * u, 5.5f * u)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Book -> {
                val p = Path().apply {
                    moveTo(12f * u, 6f * u)
                    lineTo(12f * u, 20f * u)
                    moveTo(3f * u, 4.5f * u)
                    lineTo(9.5f * u, 4.5f * u)
                    lineTo(12f * u, 6.5f * u)
                    lineTo(14.5f * u, 4.5f * u)
                    lineTo(21f * u, 4.5f * u)
                    lineTo(21f * u, 18.5f * u)
                    lineTo(14.5f * u, 18.5f * u)
                    lineTo(12f * u, 20f * u)
                    lineTo(9.5f * u, 18.5f * u)
                    lineTo(3f * u, 18.5f * u)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Copy -> {
                drawRoundRect(tint, Offset(9f * u, 9f * u), Size(12f * u, 12f * u), CornerRadius(2f * u, 2f * u), style = st)
                val p = Path().apply {
                    moveTo(6f * u, 15f * u)
                    lineTo(4.5f * u, 15f * u)
                    lineTo(3.5f * u, 14f * u)
                    lineTo(3.5f * u, 4.5f * u)
                    lineTo(4.5f * u, 3.5f * u)
                    lineTo(14f * u, 3.5f * u)
                    lineTo(15f * u, 4.5f * u)
                    lineTo(15f * u, 6f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Reply -> {
                val p = Path().apply {
                    moveTo(9f * u, 14f * u)
                    lineTo(4f * u, 9f * u)
                    lineTo(9f * u, 4f * u)
                    moveTo(20f * u, 19.5f * u)
                    lineTo(20f * u, 13f * u)
                    cubicTo(20f * u, 10f * u, 18f * u, 9f * u, 15f * u, 9f * u)
                    lineTo(4.5f * u, 9f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.SelectText -> {
                // 选取文字：带光标 I-beam 感或虚线选框图标（对齐千问「选取文字」）
                drawLine(tint, Offset(4f * u, 5f * u), Offset(4f * u, 19f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(2f * u, 5f * u), Offset(6f * u, 5f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(2f * u, 19f * u), Offset(6f * u, 19f * u), st.width, StrokeCap.Round)
                drawRoundRect(
                    tint,
                    Offset(8.5f * u, 5f * u),
                    Size(11.5f * u, 14f * u),
                    CornerRadius(2.2f * u, 2.2f * u),
                    style = st,
                )
                drawLine(tint, Offset(11.5f * u, 9.5f * u), Offset(17f * u, 9.5f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(11.5f * u, 14f * u), Offset(15.5f * u, 14f * u), st.width, StrokeCap.Round)
            }
            IconKind.Trash -> {
                drawLine(tint, Offset(4f * u, 6.5f * u), Offset(20f * u, 6.5f * u), st.width, StrokeCap.Round)
                drawRoundRect(tint, Offset(6f * u, 6.5f * u), Size(12f * u, 14f * u), CornerRadius(2f * u, 2f * u), style = st)
                drawLine(tint, Offset(9.5f * u, 3.5f * u), Offset(14.5f * u, 3.5f * u), st.width, StrokeCap.Round)
            }
            IconKind.Check -> {
                val p = Path().apply {
                    moveTo(5f * u, 12.5f * u)
                    lineTo(10f * u, 17.5f * u)
                    lineTo(19f * u, 7f * u)
                }
                drawPath(p, tint, style = st)
            }
            IconKind.ChatBubble -> {
                val p = Path().apply {
                    moveTo(20.5f * u, 11.5f * u)
                    cubicTo(20.5f * u, 6.8f * u, 16.7f * u, 3.5f * u, 12f * u, 3.5f * u)
                    cubicTo(7.3f * u, 3.5f * u, 3.5f * u, 6.8f * u, 3.5f * u, 11.5f * u)
                    cubicTo(3.5f * u, 13.4f * u, 4.1f * u, 15.1f * u, 5.1f * u, 16.4f * u)
                    lineTo(3.8f * u, 20.5f * u)
                    lineTo(8.1f * u, 19.1f * u)
                    cubicTo(9.3f * u, 19.6f * u, 10.6f * u, 19.8f * u, 12f * u, 19.8f * u)
                    cubicTo(16.7f * u, 19.8f * u, 20.5f * u, 16.2f * u, 20.5f * u, 11.5f * u)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            IconKind.Checklist -> {
                val chk = Path().apply {
                    moveTo(3.5f * u, 7.2f * u)
                    lineTo(5.6f * u, 9.3f * u)
                    lineTo(9.5f * u, 5.2f * u)
                }
                drawPath(chk, tint, style = st)
                drawLine(tint, Offset(13f * u, 7.5f * u), Offset(20.5f * u, 7.5f * u), st.width, StrokeCap.Round)
                drawCircle(tint, 2.3f * u, Offset(6f * u, 16.5f * u), style = st)
                drawLine(tint, Offset(13f * u, 16.5f * u), Offset(20.5f * u, 16.5f * u), st.width, StrokeCap.Round)
            }
            IconKind.SummaryNote -> {
                val box = Path().apply {
                    moveTo(11f * u, 4.5f * u)
                    lineTo(6f * u, 4.5f * u)
                    cubicTo(4.8f * u, 4.5f * u, 4f * u, 5.3f * u, 4f * u, 6.5f * u)
                    lineTo(4f * u, 18f * u)
                    cubicTo(4f * u, 19.2f * u, 4.8f * u, 20f * u, 6f * u, 20f * u)
                    lineTo(17.5f * u, 20f * u)
                    cubicTo(18.7f * u, 20f * u, 19.5f * u, 19.2f * u, 19.5f * u, 18f * u)
                    lineTo(19.5f * u, 13f * u)
                }
                drawPath(box, tint, style = st)
                val pen = Path().apply {
                    moveTo(18.2f * u, 3.8f * u)
                    lineTo(20.2f * u, 5.8f * u)
                    lineTo(11.8f * u, 14.2f * u)
                    lineTo(9.2f * u, 14.8f * u)
                    lineTo(9.8f * u, 12.2f * u)
                    close()
                }
                drawPath(pen, tint, style = st)
            }
            IconKind.Layers -> {
                val top = Path().apply {
                    moveTo(12f * u, 3f * u)
                    lineTo(21f * u, 7.5f * u)
                    lineTo(12f * u, 12f * u)
                    lineTo(3f * u, 7.5f * u)
                    close()
                }
                drawPath(top, tint, style = st)
                val mid = Path().apply {
                    moveTo(3f * u, 12.2f * u)
                    lineTo(12f * u, 16.7f * u)
                    lineTo(21f * u, 12.2f * u)
                }
                drawPath(mid, tint, style = st)
                val bot = Path().apply {
                    moveTo(3f * u, 16.8f * u)
                    lineTo(12f * u, 21.2f * u)
                    lineTo(21f * u, 16.8f * u)
                }
                drawPath(bot, tint, style = st)
            }
            IconKind.Calendar -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(3.5f * u, 5f * u),
                    size = Size(17f * u, 15.5f * u),
                    cornerRadius = CornerRadius(2.5f * u, 2.5f * u),
                    style = st,
                )
                drawLine(tint, Offset(8f * u, 2.8f * u), Offset(8f * u, 6.5f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(16f * u, 2.8f * u), Offset(16f * u, 6.5f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(3.5f * u, 10.2f * u), Offset(20.5f * u, 10.2f * u), st.width, StrokeCap.Round)
            }
            IconKind.Briefcase -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(3f * u, 7.5f * u),
                    size = Size(18f * u, 12.5f * u),
                    cornerRadius = CornerRadius(2.5f * u, 2.5f * u),
                    style = st,
                )
                val handle = Path().apply {
                    moveTo(8.5f * u, 7.5f * u)
                    lineTo(8.5f * u, 5.5f * u)
                    cubicTo(8.5f * u, 4.5f * u, 9.3f * u, 4f * u, 10.2f * u, 4f * u)
                    lineTo(13.8f * u, 4f * u)
                    cubicTo(14.7f * u, 4f * u, 15.5f * u, 4.5f * u, 15.5f * u, 5.5f * u)
                    lineTo(15.5f * u, 7.5f * u)
                }
                drawPath(handle, tint, style = st)
            }
            IconKind.Home -> {
                val roof = Path().apply {
                    moveTo(3.5f * u, 10.8f * u)
                    lineTo(12f * u, 3.8f * u)
                    lineTo(20.5f * u, 10.8f * u)
                }
                drawPath(roof, tint, style = st)
                val body = Path().apply {
                    moveTo(5.8f * u, 9.5f * u)
                    lineTo(5.8f * u, 19.5f * u)
                    lineTo(18.2f * u, 19.5f * u)
                    lineTo(18.2f * u, 9.5f * u)
                }
                drawPath(body, tint, style = st)
            }
            IconKind.Pin -> {
                val p = Path().apply {
                    moveTo(15f * u, 4f * u)
                    lineTo(20f * u, 9f * u)
                    lineTo(17.5f * u, 11.5f * u)
                    lineTo(16f * u, 10.8f * u)
                    lineTo(12.2f * u, 14.6f * u)
                    lineTo(13.2f * u, 17f * u)
                    lineTo(7f * u, 10.8f * u)
                    lineTo(9.4f * u, 11.8f * u)
                    lineTo(13.2f * u, 8f * u)
                    lineTo(12.5f * u, 6.5f * u)
                    close()
                }
                drawPath(p, tint, style = st)
                drawLine(tint, Offset(10f * u, 14f * u), Offset(4.5f * u, 19.5f * u), st.width, StrokeCap.Round)
            }
            IconKind.Dot -> {
                drawCircle(tint, 7.5f * u, Offset(12f * u, 12f * u), style = st)
            }
            IconKind.Grid -> {
                val r = CornerRadius(2f * u, 2f * u)
                drawRoundRect(tint, Offset(3.5f * u, 3.5f * u), Size(7f * u, 7f * u), r, style = st)
                drawRoundRect(tint, Offset(13.5f * u, 3.5f * u), Size(7f * u, 7f * u), r, style = st)
                drawRoundRect(tint, Offset(3.5f * u, 13.5f * u), Size(7f * u, 7f * u), r, style = st)
                drawRoundRect(tint, Offset(13.5f * u, 13.5f * u), Size(7f * u, 7f * u), r, style = st)
            }
            IconKind.Clock -> {
                drawCircle(tint, 8.5f * u, Offset(12f * u, 12f * u), style = st)
                drawLine(tint, Offset(12f * u, 7.5f * u), Offset(12f * u, 12f * u), st.width, StrokeCap.Round)
                drawLine(tint, Offset(12f * u, 12f * u), Offset(15.5f * u, 14f * u), st.width, StrokeCap.Round)
            }
            IconKind.Keyboard -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(2.5f * u, 5.5f * u),
                    size = Size(19f * u, 13f * u),
                    cornerRadius = CornerRadius(2.6f * u, 2.6f * u),
                    style = st,
                )
                // Row 1 keys
                val dotR = 0.85f * u
                for (x in listOf(6.2f, 9.2f, 12.0f, 14.8f, 17.8f)) {
                    drawCircle(tint, dotR, Offset(x * u, 9.2f * u))
                }
                // Row 2 keys
                for (x in listOf(7.2f, 10.4f, 13.6f, 16.8f)) {
                    drawCircle(tint, dotR, Offset(x * u, 12.2f * u))
                }
                // Spacebar
                drawLine(tint, Offset(8f * u, 15.3f * u), Offset(16f * u, 15.3f * u), st.width, StrokeCap.Round)
            }
        }
    }
}
