package ai.walnut.app.phone

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager

/**
 * 设备状态追踪：给引擎的夜间调度提供「充电、亮屏、最后一次用户交互、联网」四个事实。
 *
 * 只做只读采样，不参与任何手机操作。
 * 「最后一次用户交互」按三类信号推进：
 * 1. 亮屏 / 解锁事件（这是用户真的在动手机）；
 * 2. 桥接层的用户侧动作（确认弹窗、人工接管、停止任务）；
 * 3. 亮屏期间的工具调用。
 * 息屏后这个时间戳就冻结，因此「息屏超过 N 分钟」可以直接当成闲置判据。
 */
object WalnutDeviceStateTracker {
    @Volatile
    private var lastInteractionAt: Long = System.currentTimeMillis()

    @Volatile
    private var registered = false

    fun lastInteraction(): Long = lastInteractionAt

    fun markInteraction() {
        lastInteractionAt = System.currentTimeMillis()
    }

    fun attach(context: Context) {
        if (registered) return
        registered = true
        val app = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON,
                    Intent.ACTION_USER_PRESENT,
                    -> markInteraction()
                }
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            app.registerReceiver(receiver, filter)
        }
    }

    /** 采样一次，返回引擎可以直接塞进 JSON 的键值。 */
    fun snapshot(context: Context): Map<String, Any?> {
        val app = context.applicationContext ?: context
        val power = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
        val batteryManager = runCatching { app.getSystemService(BatteryManager::class.java) }.getOrNull()
        val batteryIntent = runCatching {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val chargeStatus = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = chargeStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            chargeStatus == BatteryManager.BATTERY_STATUS_FULL ||
            (batteryManager?.isCharging == true)
        val level = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
        val screenOn = power?.isInteractive ?: true
        val keyguard = runCatching { app.getSystemService(KeyguardManager::class.java) }.getOrNull()
        val locked = keyguard?.isKeyguardLocked == true
        val connectivity = runCatching { app.getSystemService(ConnectivityManager::class.java) }.getOrNull()
        val caps = connectivity?.let { cm ->
            cm.activeNetwork?.let { network -> cm.getNetworkCapabilities(network) }
        }
        val network = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        return mapOf(
            "ok" to true,
            "charging" to charging,
            "screenOn" to screenOn,
            "locked" to locked,
            "lastInteractionAt" to lastInteraction(),
            "network" to network,
            "batteryPercent" to level,
            "sampledAt" to System.currentTimeMillis(),
        )
    }
}
