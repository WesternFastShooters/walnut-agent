package ai.walnut.app.phone

import ai.walnut.app.sandbox.SandboxSecretVault
import ai.walnut.app.sandbox.SensitiveDataRedactor
import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Pure JVM testable helpers for Spec Chapter 1 SMS classification & filtering.
 */
object SmsPolicyHelper {
    private val OTP_KEYWORD_REGEX = Regex(
        "(验证码|校验码|动态码|动态密码|确认码|安全码|口令码|verification\\s*code|passcode|\\botp\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val DIGITS_4_TO_8_REGEX = Regex("(?<!\\d)\\d{4,8}(?!\\d)")
    private val MARKETING_REGEX = Regex(
        "(退订|回\\s*t\\b|回复\\s*td|回\\s*td|拒收请回复|限时特惠|满\\d+减\\d+|领券|免息额度|借款额度|贷款额度|点击抢购|推广短信)",
        RegexOption.IGNORE_CASE,
    )

    fun isVerificationCode(body: String): Boolean {
        val text = body.trim()
        if (text.isEmpty()) return false
        return OTP_KEYWORD_REGEX.containsMatchIn(text) && DIGITS_4_TO_8_REGEX.containsMatchIn(text)
    }

    /**
     * 验证码短信默认打码：把 4–8 位数字码替换成同长度的 *，避免验证码原文进入模型上下文后被外发
     * （Agent 侧有 web_fetch / 沙箱联网）。非验证码短信原样返回。
     */
    fun maskVerificationCode(body: String): String {
        if (!isVerificationCode(body)) return body
        return DIGITS_4_TO_8_REGEX.replace(body) { m -> "*".repeat(m.value.length) }
    }

    fun isMarketing(body: String): Boolean {
        val text = body.trim()
        if (text.isEmpty()) return false
        if (isVerificationCode(text)) return false
        return MARKETING_REGEX.containsMatchIn(text)
    }
}

/**
 * Spec Chapter 1 native Android capabilities exposed to Worker agents via PhoneBridgeServer:
 * - phone_sms_list (read-only)
 * - phone_contacts_search (read-only)
 * - phone_location (single-shot on-demand read-only)
 * - phone_system_state (read battery/DND/Bluetooth/Wi-Fi + controlled DND toggle / open settings)
 * - phone_recorder (read-only list recent recordings + user-requested visible launch; never silent record/delete)
 */
class PhoneNativeCapabilities(
    private val context: Context,
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
    private val redactor: SensitiveDataRedactor = SensitiveDataRedactor(SandboxSecretVault.shared),
) {
    private val app: Context = context.applicationContext ?: context
    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

    private fun hasPerm(permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return ""
        return runCatching {
            Instant.ofEpochMilli(ms).atZone(zoneProvider()).format(timeFmt)
        }.getOrDefault("")
    }

    /** 1.1.2 短信（只读查询，严禁写/发；默认过滤营销广告并标明验证码禁入长期记忆）。 */
    fun smsList(query: String, limit: Int, sinceHours: Int, includeMarketing: Boolean): PhoneActionResult {
        if (!hasPerm(Manifest.permission.READ_SMS)) {
            return err(
                "sms_permission_denied",
                "还没有短信读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「短信」后再试。",
            )
        }
        val maxItems = limit.coerceIn(1, 50)
        val hours = sinceHours.coerceIn(1, 720)
        val cutoffMs = System.currentTimeMillis() - hours * 3600_000L
        val q = query.trim().lowercase(Locale.ROOT)
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
        )
        return try {
            val cursor = app.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                "${Telephony.Sms.DATE} >= ?",
                arrayOf(cutoffMs.toString()),
                "${Telephony.Sms.DATE} DESC",
            ) ?: return err("sms_unavailable", "系统短信存储当前不可用。")

            val items = JSONArray()
            var hasOtp = false
            var filteredMarketing = 0
            cursor.use { c ->
                while (items.length() < maxItems && c.moveToNext()) {
                    val sender = c.getString(1).orEmpty().trim()
                    val body = c.getString(2).orEmpty().trim()
                    val dateMs = c.getLong(3)
                    if (body.isEmpty() && sender.isEmpty()) continue
                    if (!includeMarketing && SmsPolicyHelper.isMarketing(body)) {
                        filteredMarketing++
                        continue
                    }
                    if (q.isNotEmpty() && !sender.lowercase(Locale.ROOT).contains(q) && !body.lowercase(Locale.ROOT).contains(q)) {
                        continue
                    }
                    val isOtp = SmsPolicyHelper.isVerificationCode(body)
                    if (isOtp) hasOtp = true
                    items.put(
                        JSONObject()
                            .put("sender", sender)
                            .put("time", formatTime(dateMs))
                            .put("timestamp_ms", dateMs)
                            .put("body", redactor.redact(SmsPolicyHelper.maskVerificationCode(body)).take(500))
                            .put("is_otp", isOtp),
                    )
                }
            }

            val sb = StringBuilder()
            sb.append("近 ${hours} 小时共找到 ${items.length()} 条短信")
            if (filteredMarketing > 0) sb.append("（已本地过滤 $filteredMarketing 条营销短信）")
            if (hasOtp) sb.append("。\n注意：验证码已打码（不提供原文）；验证码只能由用户本人查看和输入，严禁写入长期记忆或外发。")
            sb.append('\n')
            for (i in 0 until items.length()) {
                val it = items.getJSONObject(i)
                val otpTag = if (it.optBoolean("is_otp")) "[验证码·禁存记忆] " else ""
                sb.append("- [").append(it.optString("time")).append("] ")
                    .append(it.optString("sender")).append(": ")
                    .append(otpTag).append(it.optString("body")).append('\n')
            }
            if (items.length() == 0) sb.append("（无匹配短信）")
            PhoneActionResult(ok = true, text = sb.toString().trim())
        } catch (_: SecurityException) {
            err("sms_permission_denied", "系统拒绝读取短信，请确认已授予「短信」权限。")
        } catch (e: Throwable) {
            err("sms_failed", "读取短信失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 1.1.3 通讯录（只读查询号码与真人映射，严禁修改）。 */
    fun contactsSearch(query: String, limit: Int): PhoneActionResult {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
            return err(
                "contacts_permission_denied",
                "还没有通讯录读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「通讯录」后再试。",
            )
        }
        val q = query.trim()
        val maxItems = limit.coerceIn(1, 50)
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
        )
        return try {
            val selection: String?
            val selectionArgs: Array<String>?
            if (q.isEmpty()) {
                selection = null
                selectionArgs = null
            } else {
                val like = "%$q%"
                selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR " +
                    "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ? OR " +
                    "${ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER} LIKE ?"
                selectionArgs = arrayOf(like, like, like)
            }
            val cursor = app.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            ) ?: return err("contacts_unavailable", "系统通讯录服务当前不可用。")

            val seen = HashSet<String>()
            val lines = ArrayList<String>(maxItems)
            cursor.use { c ->
                while (lines.size < maxItems && c.moveToNext()) {
                    val contactId = c.getLong(0)
                    val name = c.getString(1).orEmpty().trim()
                    val number = c.getString(2).orEmpty().trim()
                    val normalized = c.getString(3).orEmpty().trim().ifEmpty { number }
                    if (name.isEmpty() && number.isEmpty()) continue
                    val dedupKey = "$contactId:${normalized.replace(Regex("[\\s-]"), "")}"
                    if (!seen.add(dedupKey)) continue
                    lines += "- $name：$number"
                }
            }
            val text = if (lines.isEmpty()) {
                if (q.isEmpty()) "通讯录中没有查到联系人。" else "通讯录中未找到匹配「$q」的联系人。"
            } else {
                "通讯录查询结果（共 ${lines.size} 条，只读）：\n${lines.joinToString("\n")}"
            }
            PhoneActionResult(ok = true, text = text)
        } catch (_: SecurityException) {
            err("contacts_permission_denied", "系统拒绝读取通讯录，请确认已授予「通讯录」权限。")
        } catch (e: Throwable) {
            err("contacts_failed", "查询通讯录失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 通话记录 / 未接来电（只读查询，严禁拨号、修改或删除）。 */
    @Suppress("MissingPermission")
    fun callLogList(query: String, missedOnly: Boolean, limit: Int, sinceHours: Int): PhoneActionResult {
        if (!hasPerm(Manifest.permission.READ_CALL_LOG)) {
            return err(
                "call_log_permission_denied",
                "还没有通话记录读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「通话记录」后再试。",
            )
        }
        val maxItems = limit.coerceIn(1, 50)
        val hours = sinceHours.coerceIn(1, 720)
        val cutoffMs = System.currentTimeMillis() - hours * 3600_000L
        val q = query.trim().lowercase(Locale.ROOT)
        val projection = arrayOf(
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
        )
        val selection = if (missedOnly) {
            "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.TYPE} = ?"
        } else {
            "${CallLog.Calls.DATE} >= ?"
        }
        val selectionArgs = if (missedOnly) {
            arrayOf(cutoffMs.toString(), CallLog.Calls.MISSED_TYPE.toString())
        } else {
            arrayOf(cutoffMs.toString())
        }
        return try {
            val cursor = app.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${CallLog.Calls.DATE} DESC",
            ) ?: return err("call_log_unavailable", "系统通话记录服务当前不可用。")

            val lines = ArrayList<String>(maxItems)
            cursor.use { c ->
                while (lines.size < maxItems && c.moveToNext()) {
                    val cachedName = c.getString(0).orEmpty().trim()
                    val number = c.getString(1).orEmpty().trim()
                    val type = c.getInt(2)
                    val dateMs = c.getLong(3)
                    val durationSec = c.getLong(4).coerceAtLeast(0L)
                    if (cachedName.isEmpty() && number.isEmpty()) continue
                    if (q.isNotEmpty() && !cachedName.lowercase(Locale.ROOT).contains(q) && !number.lowercase(Locale.ROOT).contains(q)) {
                        continue
                    }
                    val typeLabel = when (type) {
                        CallLog.Calls.INCOMING_TYPE -> "来电"
                        CallLog.Calls.OUTGOING_TYPE -> "去电"
                        CallLog.Calls.MISSED_TYPE -> "未接"
                        CallLog.Calls.REJECTED_TYPE -> "拒接"
                        CallLog.Calls.BLOCKED_TYPE -> "已拦截"
                        else -> "通话"
                    }
                    val who = when {
                        cachedName.isNotEmpty() && number.isNotEmpty() -> "$cachedName（$number）"
                        cachedName.isNotEmpty() -> cachedName
                        else -> number
                    }
                    val dur = if (durationSec > 0L) " · ${durationSec}秒" else ""
                    lines += "- [${formatTime(dateMs)}] [$typeLabel] ${redactor.redact(who)}$dur"
                }
            }
            val title = if (missedOnly) "近 ${hours} 小时未接来电" else "近 ${hours} 小时通话记录"
            val text = if (lines.isEmpty()) {
                "$title（只读）：（无匹配记录）"
            } else {
                "$title（共 ${lines.size} 条，只读）：\n${lines.joinToString("\n")}"
            }
            PhoneActionResult(ok = true, text = text)
        } catch (_: SecurityException) {
            err("call_log_permission_denied", "系统拒绝读取通话记录，请确认已授予「通话记录」权限。")
        } catch (e: Throwable) {
            err("call_log_failed", "读取通话记录失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 1.4.1 定位（按需查一次当前位置，不跑后台轨迹，不改系统定位开关）。 */
    @Suppress("MissingPermission")
    fun readLocation(): PhoneActionResult {
        val hasFine = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
        val hasCoarse = hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!hasFine && !hasCoarse) {
            return err(
                "location_permission_denied",
                "还没有定位权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「位置信息（使用期间允许）」后再试。",
            )
        }
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return err("location_unavailable", "系统定位服务不可用。")

        val providers = buildList {
            if (hasFine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.PASSIVE_PROVIDER)
            }
        }

        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }

        val now = System.currentTimeMillis()
        if ((best == null || now - best.time > 10 * 60_000L) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val activeProvider = providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
            if (activeProvider != null) {
                val fresh = fetchSingleLocationApi30(lm, activeProvider)
                if (fresh != null) best = fresh
            }
        }

        if (best == null) {
            return err("location_empty", "暂时未能获取到当前位置（可能室内无信号或系统定位开关未开启）。")
        }

        val address = bestEffortGeocode(best.latitude, best.longitude)
        val lines = buildList {
            add("当前位置（按需单次读取）：")
            add("- 经纬度：${"%.6f".format(Locale.US, best.latitude)}, ${"%.6f".format(Locale.US, best.longitude)}")
            if (!address.isNullOrBlank()) add("- 参考地址：$address")
            add("- 精度：约 ${best.accuracy.toInt()} 米（来源：${best.provider ?: "unknown"}）")
            add("- 获取时间：${formatTime(best.time)}")
        }
        return PhoneActionResult(ok = true, text = lines.joinToString("\n"))
    }

    @Suppress("MissingPermission")
    private fun fetchSingleLocationApi30(lm: LocationManager, provider: String): Location? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var result: Location? = null
        val cancel = CancellationSignal()
        val exec = Executors.newSingleThreadExecutor()
        return try {
            lm.getCurrentLocation(provider, cancel, exec) { loc ->
                result = loc
                latch.countDown()
            }
            if (!latch.await(5, TimeUnit.SECONDS)) {
                cancel.cancel()
            }
            result
        } catch (_: Throwable) {
            null
        } finally {
            exec.shutdownNow()
        }
    }

    @Suppress("DEPRECATION")
    private fun bestEffortGeocode(lat: Double, lng: Double): String? = runCatching {
        if (!Geocoder.isPresent()) return null
        val list = Geocoder(app, Locale.getDefault()).getFromLocation(lat, lng, 1)
        list?.firstOrNull()?.getAddressLine(0)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** 1.4.2 系统状态（查询电量/勿扰/蓝牙/Wi-Fi，按指令切换勿扰或跳系统设置页）。 */
    fun systemState(action: String, dndEnabled: Boolean?, target: String): PhoneActionResult {
        val act = action.trim().lowercase(Locale.ROOT).ifEmpty { "get" }
        return when (act) {
            "get" -> readSystemState()
            "set_dnd" -> setDndMode(dndEnabled)
            "open_settings" -> openSettingsTarget(target)
            else -> err("invalid_action", "不支持的系统状态操作：$action（仅支持 get / set_dnd / open_settings）。")
        }
    }

    private fun readSystemState(): PhoneActionResult {
        // 1. Battery (read-only)
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val intentStatus = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val levelFromBm = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val levelFromIntent = intentStatus?.let { i ->
            val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (l >= 0 && s > 0) (l * 100) / s else null
        }
        val batteryPct = levelFromBm ?: levelFromIntent ?: -1
        val chargeStatus = intentStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = chargeStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            chargeStatus == BatteryManager.BATTERY_STATUS_FULL ||
            (bm?.isCharging == true)

        // 2. DND (Do Not Disturb)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val dndFilter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        val dndOn = dndFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            dndFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        val dndPolicyGranted = nm?.isNotificationPolicyAccessGranted == true

        // 3. Wi-Fi
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeCaps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val wifiConnected = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val wm = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiEnabled = runCatching { wm?.isWifiEnabled }.getOrNull()

        // 4. Bluetooth
        val btManager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val btEnabled = runCatching { btManager?.adapter?.isEnabled }.getOrNull()

        val lines = buildList {
            add("手机系统状态（只读快照）：")
            add("- 电量：${if (batteryPct >= 0) "$batteryPct%" else "未知"}${if (isCharging) "（充电中）" else ""}")
            add("- 勿扰模式：${if (dndOn) "已开启" else "未开启"}（控制权限：${if (dndPolicyGranted) "已授权" else "未授权"}）")
            add("- Wi-Fi：${when {
                wifiConnected -> "已连接"
                wifiEnabled == true -> "已开启（未连接）"
                wifiEnabled == false -> "已关闭"
                else -> "未知"
            }}")
            add("- 蓝牙：${when (btEnabled) {
                true -> "已开启"
                false -> "已关闭"
                null -> "未知（需蓝牙权限或设备不支持）"
            }}")
        }
        return PhoneActionResult(ok = true, text = lines.joinToString("\n"))
    }

    private fun setDndMode(enabled: Boolean?): PhoneActionResult {
        if (enabled == null) {
            return err("invalid_arguments", "切换勿扰模式需要提供布尔参数 dnd_enabled。")
        }
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return err("dnd_unavailable", "系统通知管理服务不可用。")
        if (!nm.isNotificationPolicyAccessGranted) {
            runCatching {
                app.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return err(
                "dnd_policy_denied",
                "尚未获得「勿扰模式访问权限」，已为你打开系统授权页，开启后再试。",
            )
        }
        return try {
            nm.setInterruptionFilter(
                if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL,
            )
            PhoneActionResult(
                ok = true,
                text = if (enabled) "已开启系统勿扰模式。" else "已关闭系统勿扰模式。",
            )
        } catch (e: Throwable) {
            err("dnd_failed", "切换勿扰模式失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun openSettingsTarget(target: String): PhoneActionResult {
        val action = when (target.trim().lowercase(Locale.ROOT)) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val ok = runCatching {
            app.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        return if (ok) {
            PhoneActionResult(ok = true, text = "已打开系统设置页（$target）。")
        } else {
            err("settings_unavailable", "无法打开目标系统设置页：$target")
        }
    }

    /** 1.3.2 录音机（只读列出最近录音 + 仅在用户明确要求时拉起可见录音界面；严禁偷录与删除）。 */
    fun recorder(action: String, limit: Int, userRequested: Boolean): PhoneActionResult {
        val act = action.trim().lowercase(Locale.ROOT).ifEmpty { "list" }
        return when (act) {
            "list" -> listRecentRecordings(limit)
            "open_record" -> openRecorderVisible(userRequested)
            else -> err("invalid_action", "不支持的录音机操作：$action（仅支持 list / open_record，严禁删除或后台静默录制）。")
        }
    }

    private fun hasAudioReadPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPerm(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            hasPerm(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun listRecentRecordings(limit: Int): PhoneActionResult {
        if (!hasAudioReadPermission()) {
            return err(
                "audio_permission_denied",
                "还没有音频读取权限。请到 系统设置 → 应用 → Walnut → 权限 中开启「音乐和音频」后再试。",
            )
        }
        val maxItems = limit.coerceIn(1, 50)
        val columns = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.RELATIVE_PATH,
        )
        return try {
            val cursor = app.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                columns,
                null,
                null,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC",
            ) ?: return err("recorder_unavailable", "系统音频媒体库当前不可用。")

            val lines = ArrayList<String>(maxItems)
            val recHint = Regex("(record|voice|soundrecorder|callrec|录音|语音)", RegexOption.IGNORE_CASE)
            cursor.use { c ->
                while (lines.size < maxItems && c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1).orEmpty().trim()
                    val durationSec = (c.getLong(2) / 1000L).coerceAtLeast(0L)
                    val addedMs = c.getLong(3) * 1000L
                    val relPath = c.getString(4).orEmpty().trim()
                    if (!recHint.containsMatchIn(name) && !recHint.containsMatchIn(relPath)) continue
                    lines += "- #$id [$name] 时长 ${durationSec}s · ${formatTime(addedMs)} ($relPath)"
                }
            }
            val text = if (lines.isEmpty()) {
                "暂未在录音目录找到最近录音文件。"
            } else {
                "最近录音列表（只读，共 ${lines.size} 条）：\n${lines.joinToString("\n")}"
            }
            PhoneActionResult(ok = true, text = text)
        } catch (_: SecurityException) {
            err("audio_permission_denied", "系统拒绝读取录音文件，请确认已授予「音乐和音频」权限。")
        } catch (e: Throwable) {
            err("recorder_failed", "列出录音失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun openRecorderVisible(userRequested: Boolean): PhoneActionResult {
        if (!userRequested) {
            return err(
                "recorder_explicit_request_required",
                "红线拦截：仅在用户明确要求开始录音时才允许拉起录音机，严禁静默或未经确认录音。",
            )
        }
        val intent = Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { app.startActivity(intent) }.isSuccess) {
            return PhoneActionResult(ok = true, text = "已为你拉起系统录音机界面，你可以直接开始或停止录制。")
        }
        // Fallback: try launching an installed voice recorder app visibly
        val pm = app.packageManager
        val knownRecorders = listOf(
            "com.android.soundrecorder",
            "com.google.android.apps.recorder",
            "com.miui.voiceassist",
            "com.sec.android.app.voicenote",
            "com.huawei.soundrecorder",
            "com.coloros.soundrecorder",
            "com.vivo.soundrecorder",
        )
        for (pkg in knownRecorders) {
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { app.startActivity(launch) }.isSuccess) {
                return PhoneActionResult(ok = true, text = "已为你打开录音机应用（$pkg），请按需控制录制。")
            }
        }
        return err("recorder_not_found", "未找到系统录音机应用，无法拉起录制界面。")
    }

    private fun err(code: String, message: String): PhoneActionResult =
        PhoneActionResult(ok = false, text = message, error = code)
}
