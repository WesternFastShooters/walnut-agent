package ai.walnut.app.ambient

import android.content.Context
import kotlinx.coroutines.CoroutineScope

/**
 * Release 构建空实现：确保测试回放注入器与导出广播接收器不会进入正式包。
 */
object AmbientReplayHook {
    fun register(
        context: Context,
        scope: CoroutineScope,
        onSegment: (UtteranceSegment) -> Unit,
    ): AutoCloseable? = null
}
