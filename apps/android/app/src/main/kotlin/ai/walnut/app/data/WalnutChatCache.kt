package ai.walnut.app.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/** 轻量聊天记录缓存：冷启动时先渲染上次的频道与消息，再由引擎数据覆盖。 */
object WalnutChatCache {
    private const val FILE_NAME = "walnut-chat-cache.json"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun load(context: Context): JSONObject? {
        val target = file(context)
        if (!target.exists()) return null
        return runCatching { JSONObject(target.readText()) }.getOrNull()
    }

    fun save(context: Context, text: String) {
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.writeText(text)
            tmp.delete()
        }
    }
}
