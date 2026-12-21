package ai.walnut.app.ambient

import ai.walnut.app.MainActivity
import ai.walnut.app.data.WalnutApiClient
import ai.walnut.app.runtime.WalnutRuntimeController
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 桌面 / 跨应用全局语音唤醒浮层（类小爱同学底部流光条 + 顶部半透明回复卡）：
 * - 平时完全不占位、不显示悬浮球；仅在命中自定义唤醒词（或用户主动测试唤醒）时弹出；
 * - 底部浮现「我在听…」流光胶囊条（支持继续说话或直接打字发送）；
 * - 收到指令后调用本机 Walnut 引擎，在屏幕上方浮现半透明回复卡并实时刷新回答；
 * - 未授悬浮窗权限时自动回退拉起主界面，绝不静默失败。
 */
object WalnutWakeOverlayController {
    private const val TAG = "WalnutWakeOverlay"
    private const val CHANNEL_ID = "everything"
    private const val FOLLOWUP_WINDOW_MS = 15_000L
    private const val COOLDOWN_MS = 2_500L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val apiClient = WalnutApiClient()

    private val showing = AtomicBoolean(false)
    private val awaitingSpeechUntilMs = AtomicLong(0L)
    private val lastWakeTriggerMs = AtomicLong(0L)

    @Volatile private var windowManager: WindowManager? = null
    @Volatile private var rootContainer: FrameLayout? = null
    @Volatile private var bottomView: View? = null
    @Volatile private var topView: View? = null
    @Volatile private var pulseAnim: ObjectAnimator? = null
    @Volatile private var levelCollectJob: Job? = null
    @Volatile private var activeQueryJob: Job? = null
    @Volatile private var autoHideRunnable: Runnable? = null

    // View refs on main thread
    private var statusPillLabel: TextView? = null
    private var inputField: EditText? = null
    private var pulseDot: View? = null
    private var topQueryView: TextView? = null
    private var topReplyView: TextView? = null
    private var currentWakePhrase: String = ""

    fun isShowing(): Boolean = showing.get()

    /** 浮层刚唤出且正在等待用户说出后续指令时，由 WalnutAmbientAudioService 直接把下一句转写投喂进来。 */
    fun isListeningForFollowup(nowMs: Long = System.currentTimeMillis()): Boolean =
        showing.get() && nowMs <= awaitingSpeechUntilMs.get()

    fun showFromWakeWord(context: Context, wakePhrase: String, trailingCommand: String = "") {
        val now = System.currentTimeMillis()
        val prev = lastWakeTriggerMs.get()
        if (now - prev < COOLDOWN_MS && trailingCommand.isBlank() && showing.get()) return
        lastWakeTriggerMs.set(now)

        val app = context.applicationContext ?: context
        val canOverlay = Settings.canDrawOverlays(app)
        Log.i(
            TAG,
            "[wake] showFromWakeWord phrase=\"$wakePhrase\" trailing=\"$trailingCommand\" canDrawOverlays=$canOverlay showing=${showing.get()}",
        )
        if (!canOverlay) {
            Log.w(TAG, "Overlay permission not granted; bringing MainActivity to foreground.")
            runCatching {
                app.startActivity(
                    Intent(app, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            return
        }

        mainHandler.post {
            showOverlayOnMain(app, wakePhrase.trim().ifEmpty { "Walnut" }, trailingCommand.trim())
        }
    }

    fun onSpokenCommand(context: Context, spokenText: String) {
        val clean = spokenText.trim()
        if (clean.isEmpty()) return
        awaitingSpeechUntilMs.set(0L)
        val app = context.applicationContext ?: context
        mainHandler.post {
            if (!showing.get()) return@post
            submitQueryOnMain(app, clean)
        }
    }

    /** 说话过程中实时把本地流式转写的中间文字动态显示在底部条里。 */
    fun updatePartialTranscript(partialText: String) {
        val clean = partialText.trim()
        if (clean.isEmpty()) return
        mainHandler.post {
            if (!showing.get() || !isListeningForFollowup()) return@post
            val edit = inputField ?: return@post
            if (edit.text?.toString() != clean) {
                edit.setText(clean)
                edit.setSelection(clean.length)
            }
            statusPillLabel?.text = "正在听…"
        }
    }

    fun dismiss() {
        mainHandler.post { dismissOnMain() }
    }

    private fun showOverlayOnMain(app: Context, wakePhrase: String, trailingCommand: String) {
        currentWakePhrase = wakePhrase
        cancelAutoHide()

        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm

        if (!showing.get()) {
            val container = object : FrameLayout(app) {
                override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                    if (event?.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        dismissOnMain()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                setBackgroundColor(Color.TRANSPARENT)
                // 点击空白区域（非顶部卡片、非底部条）直接关闭浮层，体验对齐小爱同学
                setOnClickListener { dismissOnMain() }
            }

            val bottom = buildBottomPill(app, wakePhrase)
            val bottomLp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(app, 28)
            }
            container.addView(bottom, bottomLp)

            val rootParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.FILL
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            runCatching {
                wm.addView(container, rootParams)
                rootContainer = container
                bottomView = bottom
                showing.set(true)
            }.onFailure { err ->
                Log.w(TAG, "Failed to add wake overlay: ${err.message}")
                return
            }
        }

        if (trailingCommand.isNotEmpty()) {
            awaitingSpeechUntilMs.set(0L)
            submitQueryOnMain(app, trailingCommand)
        } else {
            awaitingSpeechUntilMs.set(System.currentTimeMillis() + FOLLOWUP_WINDOW_MS)
            statusPillLabel?.text = "我在听…"
            statusPillLabel?.visibility = View.VISIBLE
            inputField?.setText("")
            inputField?.hint = "我在听，直接说或输入…"
            scheduleAutoHide(FOLLOWUP_WINDOW_MS + 3_000L)
        }
    }

    private fun submitQueryOnMain(app: Context, query: String) {
        cancelAutoHide()
        WalnutVoiceSpeaker.stop()
        ensureTopCardOnMain(app)
        topQueryView?.text = query
        topReplyView?.text = "正在思考…"
        statusPillLabel?.text = "处理中…"
        inputField?.setText("")
        inputField?.hint = "继续发消息或说话…"

        activeQueryJob?.cancel()
        activeQueryJob = scope.launch {
            runCatching {
                // 确保本地引擎在线
                if (WalnutRuntimeController.activeService == null) {
                    WalnutRuntimeController.start(app)
                }
                val sent = apiClient.sendMessage(CHANNEL_ID, query)
                val userMsgId = sent.id
                var lastText = ""
                var stableTicks = 0
                val deadline = System.currentTimeMillis() + 35_000L
                while (isActive && System.currentTimeMillis() < deadline) {
                    delay(450L)
                    val page = runCatching { apiClient.fetchChannelMessagesPage(CHANNEL_ID, limit = 10) }.getOrNull()
                        ?: continue
                    val reply = page.messages
                        .filter { it.role == "assistant" && it.id > userMsgId && it.content.isNotBlank() }
                        .maxByOrNull { it.id }
                    if (reply != null) {
                        val txt = reply.content.trim()
                        if (txt != lastText) {
                            lastText = txt
                            stableTicks = 0
                            withContext(Dispatchers.Main) {
                                topReplyView?.text = txt
                                statusPillLabel?.text = currentWakePhrase
                            }
                        } else {
                            stableTicks++
                            if (stableTicks >= 4) break
                        }
                    }
                }
                if (lastText.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        topReplyView?.text = "已发给 $currentWakePhrase，请点右上角打开对话查看详情。"
                    }
                } else {
                    val cfg = ai.walnut.app.settings.WalnutAppLinkStore.loadConfig(app)
                    val style = WakeVoiceStyle.fromId(cfg.wakeVoiceStyleId)
                    WalnutVoiceSpeaker.speak(app, lastText, style)
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    topReplyView?.text = "暂时无法连接本地引擎：${err.message ?: "请先打开 Walnut"}"
                }
            }
            withContext(Dispatchers.Main) {
                statusPillLabel?.text = currentWakePhrase
                awaitingSpeechUntilMs.set(System.currentTimeMillis() + FOLLOWUP_WINDOW_MS)
                scheduleAutoHide(25_000L)
            }
        }
    }

    private fun ensureTopCardOnMain(app: Context) {
        if (topView != null) return
        val container = rootContainer ?: return
        val card = buildTopCard(app)
        val topLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            topMargin = dp(app, 42)
        }
        container.addView(card, topLp)
        topView = card
    }

    private fun buildBottomPill(app: Context, wakePhrase: String): View {
        val wrapper = FrameLayout(app).apply {
            setPadding(dp(app, 14), dp(app, 4), dp(app, 14), dp(app, 4))
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissOnMain()
                    true
                } else false
            }
        }

        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(app, 28).toFloat()
            setColor(Color.parseColor("#EB15171E"))
            setStroke(dp(app, 2), Color.parseColor("#B08C7CF6"))
        }

        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            isClickable = true
            setPadding(dp(app, 14), dp(app, 10), dp(app, 12), dp(app, 10))
            elevation = dp(app, 10).toFloat()
        }

        val dot = View(app).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#9A84FF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(app, 10), dp(app, 10)).apply {
                marginEnd = dp(app, 8)
            }
        }
        pulseDot = dot
        pulseAnim?.cancel()
        pulseAnim = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.35f).apply {
            duration = 700L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
        levelCollectJob?.cancel()
        levelCollectJob = scope.launch {
            ai.walnut.app.settings.WalnutAmbientAudioService.inputLevel.collect { lv ->
                val scale = 1f + lv.coerceIn(0f, 1f) * 0.85f
                mainHandler.post {
                    pulseDot?.scaleX = scale
                    pulseDot?.scaleY = scale
                }
            }
        }

        val label = TextView(app).apply {
            text = "我在听…"
            setTextColor(Color.parseColor("#C7BFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(app, 8)
            }
        }
        statusPillLabel = label

        val edit = EditText(app).apply {
            hint = "对「$wakePhrase」说或输入…"
            setHintTextColor(Color.parseColor("#9A9FA8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            background = null
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    val q = v.text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) submitQueryOnMain(app, q)
                    true
                } else false
            }
        }
        inputField = edit

        val sendBtn = TextView(app).apply {
            text = "发送"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(app, 14).toFloat()
                setColor(Color.parseColor("#6E5CF6"))
            }
            setPadding(dp(app, 12), dp(app, 6), dp(app, 12), dp(app, 6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(app, 6)
            }
            setOnClickListener {
                val q = edit.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) submitQueryOnMain(app, q)
            }
        }

        val closeBtn = TextView(app).apply {
            text = "✕"
            setTextColor(Color.parseColor("#AEB4C0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(app, 10), dp(app, 4), dp(app, 6), dp(app, 4))
            setOnClickListener { dismissOnMain() }
        }

        row.addView(dot)
        row.addView(label)
        row.addView(edit)
        row.addView(sendBtn)
        row.addView(closeBtn)
        wrapper.addView(row)
        return wrapper
    }

    private fun buildTopCard(app: Context): View {
        val wrapper = FrameLayout(app).apply {
            setPadding(dp(app, 14), dp(app, 4), dp(app, 14), dp(app, 4))
        }

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(app, 22).toFloat()
            setColor(Color.parseColor("#EB15171E"))
            setStroke(dp(app, 1), Color.parseColor("#38FFFFFF"))
        }

        val col = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            isClickable = true
            setPadding(dp(app, 16), dp(app, 14), dp(app, 16), dp(app, 14))
            elevation = dp(app, 12).toFloat()
        }

        val headerRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val queryTv = TextView(app).apply {
            setTextColor(Color.parseColor("#B4BAC6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topQueryView = queryTv

        val openBtn = TextView(app).apply {
            text = "打开对话"
            setTextColor(Color.parseColor("#A79BFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(app, 10), dp(app, 4), dp(app, 6), dp(app, 4))
            setOnClickListener {
                dismissOnMain()
                runCatching {
                    app.startActivity(
                        Intent(app, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
            }
        }

        val closeTopBtn = TextView(app).apply {
            text = "✕"
            setTextColor(Color.parseColor("#9A9FA8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(app, 8), dp(app, 4), dp(app, 4), dp(app, 4))
            setOnClickListener { dismissOnMain() }
        }

        headerRow.addView(queryTv)
        headerRow.addView(openBtn)
        headerRow.addView(closeTopBtn)

        val scroll = ScrollView(app).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(app, 8)
            }
        }

        val replyTv = TextView(app).apply {
            setTextColor(Color.parseColor("#F5F7FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(app, 3).toFloat(), 1f)
            maxLines = 8
            ellipsize = TextUtils.TruncateAt.END
        }
        topReplyView = replyTv
        scroll.addView(replyTv)

        col.addView(headerRow)
        col.addView(scroll)
        wrapper.addView(col)
        return wrapper
    }

    private fun dismissOnMain() {
        cancelAutoHide()
        WalnutVoiceSpeaker.stop()
        activeQueryJob?.cancel()
        activeQueryJob = null
        awaitingSpeechUntilMs.set(0L)
        levelCollectJob?.cancel()
        levelCollectJob = null
        pulseAnim?.cancel()
        pulseAnim = null
        val wm = windowManager
        rootContainer?.let { v -> runCatching { wm?.removeViewImmediate(v) } }
        rootContainer = null
        topView = null
        bottomView = null
        statusPillLabel = null
        inputField = null
        pulseDot = null
        topQueryView = null
        topReplyView = null
        showing.set(false)
    }

    private fun scheduleAutoHide(delayMs: Long) {
        cancelAutoHide()
        val r = Runnable { dismissOnMain() }
        autoHideRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelAutoHide() {
        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRunnable = null
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()
}
