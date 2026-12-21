package ai.walnut.app.ui.components

import android.content.Context
import android.graphics.Color as AndroidColor
import android.text.Selection
import android.text.Spannable
import android.util.TypedValue
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 用系统原生 TextView 显示文字，进入时整段文字已被选中。
 * 选区高亮、两侧拖动手柄和浮动菜单都走系统自带的文字选择交互。
 */
@Composable
fun NativeSelectableText(
    text: CharSequence,
    textColor: Color,
    fontSizeSp: Float,
    extraLineSpacingSp: Float = 0f,
    onTapDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val colorArgb = textColor.toArgb()
    val textSizePx = with(density) { fontSizeSp.sp.toPx() }
    val lineSpacingPx = with(density) { extraLineSpacingSp.sp.toPx() }
    val autoSelected = remember { AtomicBoolean(false) }
    val currentOnTapDismiss by rememberUpdatedState(onTapDismiss)

    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextView(context).apply {
                setPadding(0, 0, 0, 0)
                setBackgroundColor(AndroidColor.TRANSPARENT)
                setTextIsSelectable(true)
                isFocusable = true
                isFocusableInTouchMode = true
                includeFontPadding = false
                setTextColor(colorArgb)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                setLineSpacing(lineSpacingPx, 1f)
                setOnTouchListener(
                    TapDismissTouchListener(context) { currentOnTapDismiss?.invoke() },
                )
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
        },
        update = { tv ->
            tv.setTextColor(colorArgb)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            tv.setLineSpacing(lineSpacingPx, 1f)
            val plain = text.toString()
            if (tv.text?.toString() != plain) {
                tv.text = text
            }
            if (plain.isNotEmpty() && autoSelected.compareAndSet(false, true)) {
                tv.post {
                    if (tv.isAttachedToWindow) {
                        selectAllNative(tv)
                    } else {
                        tv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) {
                                v.removeOnAttachStateChangeListener(this)
                                v.post { selectAllNative(v as TextView) }
                            }

                            override fun onViewDetachedFromWindow(v: View) = Unit
                        })
                    }
                }
            }
        },
    )
}

/**
 * 识别一次普通的轻点（短按且几乎没移动），忽略长按和拖动。
 * 自动全选时注入的模拟长按按住时间超过长按阈值，所以不会被当成轻点。
 */
private class TapDismissTouchListener(
    context: Context,
    private val onTap: () -> Unit,
) : View.OnTouchListener {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout()
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var tapCandidate = false

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                downTime = event.eventTime
                tapCandidate = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (tapCandidate &&
                    (kotlin.math.abs(event.rawX - downX) > touchSlop ||
                        kotlin.math.abs(event.rawY - downY) > touchSlop)
                ) {
                    tapCandidate = false
                }
            }
            MotionEvent.ACTION_UP -> {
                val isTap = tapCandidate &&
                    event.eventTime - downTime < longPressTimeout &&
                    kotlin.math.abs(event.rawX - downX) <= touchSlop &&
                    kotlin.math.abs(event.rawY - downY) <= touchSlop
                tapCandidate = false
                if (isTap) v.post { onTap() }
            }
            MotionEvent.ACTION_CANCEL -> tapCandidate = false
        }
        return false
    }
}

/**
 * 先对文字发一次系统长按手势，让 TextView 进入原生的选区状态（系统手柄 + 浮动菜单），
 * 再把选区扩展到整段文字。
 */
private fun selectAllNative(tv: TextView) {
    val spannable = tv.text as? Spannable ?: return
    if (spannable.length == 0) return
    if (!tv.requestFocus()) {
        tv.requestFocusFromTouch()
    }
    val longPressDelayMs = ViewConfiguration.getLongPressTimeout() + 150L
    tv.postDelayed({
        if (!tv.isAttachedToWindow || tv.length() == 0) return@postDelayed
        val x = 8f
        val y = tv.compoundPaddingTop + tv.lineHeight / 2f
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = makeTouchEvent(MotionEvent.ACTION_DOWN, downTime, downTime, x, y)
        tv.dispatchTouchEvent(down)
        down.recycle()
        tv.postDelayed({
            val upTime = android.os.SystemClock.uptimeMillis()
            val up = makeTouchEvent(MotionEvent.ACTION_UP, downTime, upTime, x, y)
            tv.dispatchTouchEvent(up)
            up.recycle()
            tv.postDelayed({
                val sp = tv.text as? Spannable ?: return@postDelayed
                Selection.setSelection(sp, 0, sp.length)
            }, 150L)
        }, longPressDelayMs)
    }, 60L)
}

private fun makeTouchEvent(action: Int, downTime: Long, eventTime: Long, x: Float, y: Float): MotionEvent {
    val properties = arrayOf(
        MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        },
    )
    val coords = arrayOf(
        MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        },
    )
    return MotionEvent.obtain(
        downTime,
        eventTime,
        action,
        1,
        properties,
        coords,
        0,
        0,
        1f,
        1f,
        0,
        0,
        InputDevice.SOURCE_TOUCHSCREEN,
        0,
    )
}
