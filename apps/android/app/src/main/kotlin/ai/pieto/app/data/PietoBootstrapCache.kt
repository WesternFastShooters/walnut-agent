package ai.pieto.app.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 本机引擎冷启动期间先展示上一次 `/api/bootstrap` 原始响应的本地快照，
 * 避免进入 App 只能看到空页和“正在连接服务”。
 */
object PietoBootstrapCache {
    private const val FILE_NAME = "pieto-bootstrap-cache.json"

    fun load(context: Context): JSONObject? {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun save(context: Context, text: String) {
        runCatching {
            val dir = context.filesDir
            val target = File(dir, FILE_NAME)
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
