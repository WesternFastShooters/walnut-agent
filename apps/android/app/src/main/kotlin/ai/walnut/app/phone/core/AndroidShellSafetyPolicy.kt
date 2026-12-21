package ai.walnut.app.phone.core

enum class ShellBlockCategory(val displayName: String) {
    STORAGE_DESTRUCTION("删除/破坏手机存储与文件"),
    PACKAGE_TAMPERING("卸载/清空/篡改应用或权限"),
    SYSTEM_POLICY_MUTATION("修改系统安全设置或设备策略"),
    TELECOM_ABUSE("底层发短信/拨号/广播调用"),
    INPUT_GATE_BYPASS("绕过屏幕安全网关的直接输入注入"),
    DEVICE_POWER_OR_ROOT("设备重启/擦除/提权操作"),
    OBFUSCATED_SUBSHELL("嵌套子 Shell 或混淆执行"),
    SHELL_METACHAR("含 Shell 元字符（拼接/重定向/展开）"),
    NOT_WHITELISTED("非只读白名单命令"),
}

sealed interface ShellVerdict {
    data object RequireConfirm : ShellVerdict
    data class Blocked(val category: ShellBlockCategory, val reason: String) : ShellVerdict
}

/**
 * `android_shell`（UID 2000）的确定性策略：**只读白名单**。
 *
 * 1. 先跑一遍旧的黑名单分类，只用来给出更准确的拦截类别（删文件、改设置、拨号……）；
 * 2. 命令里出现任何 shell 元字符（含引号内）一律拒绝：`; & | ( ) { } $ ` * ? [ ] < > \ ! # ~ ' "` 与换行；
 * 3. 剩下的按空白切词，第一个词必须是白名单里的只读命令，子命令/参数也要逐个过白名单；
 * 4. 其余一律 Blocked，且不提供弹窗放行。通过白名单的命令仍需用户单次确认（[ShellVerdict.RequireConfirm]）。
 */
object AndroidShellSafetyPolicy {
    private val DESTRUCTIVE_BINS = setOf(
        "rm", "rmdir", "unlink", "shred", "truncate", "dd", "mkfs", "mke2fs", "wipefs", "format",
    )
    private val PM_BLOCKED_SUBS = setOf(
        "uninstall", "clear", "disable", "disable-user", "disable-until-used", "hide", "suspend",
        "install", "install-create", "install-write", "install-commit",
        "grant", "revoke", "set-permission-flags", "reset-permissions", "set-home-activity",
    )
    private val SETTINGS_BLOCKED_SUBS = setOf("put", "delete", "reset")
    private val APPOPS_BLOCKED_SUBS = setOf("set", "reset", "write-settings")
    private val CMD_SYSTEM_MUTATION_SERVICES = setOf("device_policy", "lock_settings", "role", "permission", "overlay")
    private val TELECOM_SERVICES = setOf("isms", "phone", "iphonesubinfo", "telecom")
    private val SERVICE_CALL_BLOCKED = setOf("isms", "phone", "iphonesubinfo", "telecom", "activity", "package")
    private val INPUT_BYPASS_BINS = setOf("input", "sendevent", "uiautomator", "monkey")
    private val POWER_ROOT_BINS = setOf(
        "reboot", "shutdown", "recovery", "fastboot", "su", "magisk", "setenforce", "mount", "umount", "chmod", "chown",
    )
    private val SVC_BLOCKED_SUBS = setOf("power", "usb", "nfc", "data")
    private val WRAPPER_BINS = setOf("toybox", "busybox", "env", "nohup", "nice", "time", "command", "exec")
    private val AM_START_SUBS = setOf("start", "start-activity", "startservice", "start-foreground-service")
    private val AM_BLOCKED_PATTERNS = listOf(
        "android.intent.action.call",
        "android.intent.action.sendto",
        "android.intent.action.send",
        "android.intent.action.delete",
        "android.intent.action.uninstall_package",
        "android.intent.action.install_package",
        "tel:",
        "sms:",
        "smsto:",
        "mms:",
        "mmsto:",
        "package:",
    )
    private val PROTECTED_WRITE_PREFIXES = listOf("/sdcard", "/storage/", "/data/")
    private val ENV_ASSIGN_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*$")

    fun evaluate(rawCommand: String): ShellVerdict {
        if (rawCommand.isBlank() || rawCommand.contains('\u0000')) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "空命令或非法字符")
        }
        if (rawCommand.length > MAX_COMMAND_LEN) {
            return ShellVerdict.Blocked(ShellBlockCategory.NOT_WHITELISTED, "命令过长（>$MAX_COMMAND_LEN 字符）")
        }
        // 1) 旧黑名单只负责给出更贴切的类别；它漏掉的写法由后面的白名单兜底拒绝
        legacyCategorize(rawCommand)?.let { return it }
        // 2) 任何元字符（包括藏在引号里的）直接拒绝
        rawCommand.firstOrNull { it in METACHARS || (it.isISOControl() && it != ' ' && it != '\t') }?.let { ch ->
            val shown = when (ch) {
                '\n' -> "换行"
                '\r' -> "回车符"
                '\t' -> "制表符"
                else -> ch.toString()
            }
            return ShellVerdict.Blocked(ShellBlockCategory.SHELL_METACHAR, "包含 shell 元字符「$shown」，只允许单条只读命令")
        }
        // 3) 只读白名单
        val tokens = rawCommand.trim().split(Regex("[ \t]+")).filter { it.isNotEmpty() }
        tokens.firstOrNull { !SAFE_TOKEN.matches(it) }?.let { bad ->
            return ShellVerdict.Blocked(ShellBlockCategory.SHELL_METACHAR, "参数「${bad.take(40)}」含不允许的字符")
        }
        return ReadOnlyWhitelist.check(tokens)
            ?.let { reason -> ShellVerdict.Blocked(ShellBlockCategory.NOT_WHITELISTED, reason) }
            ?: ShellVerdict.RequireConfirm
    }

    private fun legacyCategorize(rawCommand: String): ShellVerdict.Blocked? {
        detectObfuscation(rawCommand)?.let { return it }
        val segments = splitSegments(rawCommand)
        for (segment in segments) {
            checkRedirection(segment)?.let { return it }
            val rawTokens = tokenize(segment)
            val tokens = unwrapLeadingEnvAndWrappers(rawTokens)
            if (tokens.isEmpty()) continue
            evaluateTokens(tokens)?.let { return it }
        }
        return null
    }

    private const val MAX_COMMAND_LEN = 400
    private val METACHARS = setOf(
        ';', '&', '|', '(', ')', '{', '}', '$', '`', '*', '?', '[', ']', '<', '>', '\\', '!', '#', '~',
        '\'', '"', '\n', '\r',
    )
    private val SAFE_TOKEN = Regex("^[A-Za-z0-9._/:,+%=@-]+$")

    /**
     * 只读命令白名单。每条规则拿到完整 token 列表（tokens[0] 是命令名），通过返回 null，否则返回拒绝原因。
     * 刻意保守：没列出来的命令、子命令或参数全部拒绝。
     */
    internal object ReadOnlyWhitelist {
        private val PKG = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val PROP_KEY = Regex("^[A-Za-z0-9._-]+$")
        private val SETTING_KEY = Regex("^[A-Za-z0-9._-]+$")
        private val SVC_NAME = Regex("^[A-Za-z0-9_.-]+$")
        private val FLAG = Regex("^-[A-Za-z]{1,4}$")
        private val SETTINGS_NS = setOf("system", "secure", "global")
        private val READ_PATH_PREFIXES = listOf(
            "/proc/", "/sys/class/", "/sys/devices/system/cpu/", "/sys/kernel/", "/data/local/tmp/",
            "/system/build.prop", "/vendor/build.prop", "/product/build.prop",
        )
        private val PS_FLAGS = setOf("-A", "-e", "-f", "-l", "-o", "-p", "-T", "-Z", "-w")
        private val LS_FLAGS = Regex("^-[aAlhdRrtS1FiZn]{1,6}$")
        private val DF_FLAGS = setOf("-h", "-k", "-a", "-H")
        private val UNAME_FLAGS = setOf("-a", "-r", "-m", "-s", "-n", "-v", "-o")
        private val PM_LIST_TARGETS = setOf(
            "packages", "permissions", "permission-groups", "features", "libraries", "users", "instrumentation",
        )
        private val PM_LIST_FLAGS = setOf("-3", "-s", "-d", "-e", "-f", "-i", "-u", "-U", "-a", "-g", "--user", "--show-versioncode")
        /** dumpsys 带参数时只允许这些「只打印」服务；battery/deviceidle/batterystats 等带参数可改状态，只能裸查。 */
        private val DUMPSYS_ARG_SERVICES = setOf(
            "package", "meminfo", "gfxinfo", "activity", "window", "cpuinfo", "procstats", "display",
            "SurfaceFlinger", "notification", "connectivity", "wifi", "netstats", "media.audio_flinger", "audio",
        )
        private val DUMPSYS_SECTIONS = setOf(
            "activities", "top", "recents", "processes", "services", "broadcasts", "intents", "providers",
            "permissions", "lmk", "windows", "displays", "policy", "visible", "lastanr", "a", "w", "p",
        )
        private val DUMPSYS_FLAGS = setOf("-a", "-h", "-l")
        private val DUMPSYS_MUTATING_ARGS = setOf(
            "set", "reset", "unplug", "enable", "disable", "force-idle", "unforce", "whitelist", "step",
            "run", "clear", "write", "put", "delete", "kill", "--reset", "--enable", "--disable", "--checkin",
        )

        fun check(tokens: List<String>): String? {
            if (tokens.isEmpty()) return "空命令"
            val bin = tokens[0]
            if ('/' in bin) return "命令必须直接写命令名，不允许带路径（$bin）"
            val args = tokens.drop(1)
            return when (bin) {
                "getprop" -> when {
                    args.isEmpty() -> null
                    args.size == 1 && PROP_KEY.matches(args[0]) -> null
                    else -> "getprop 只允许 `getprop [属性名]`"
                }
                "id", "whoami", "uptime", "getenforce", "nproc" -> if (args.isEmpty()) null else "$bin 不接受参数"
                "uname" -> if (args.all { it in UNAME_FLAGS }) null else "uname 只允许只读开关"
                "date" -> if (args.isEmpty() || (args.size == 1 && args[0].startsWith("+"))) null
                else "date 只允许查询（不带参数或 +格式），带参数可能改系统时间"
                "df" -> if (args.all { it in DF_FLAGS || it.startsWith("/") }) null else "df 参数不在白名单"
                "free" -> if (args.all { it in setOf("-h", "-k", "-m", "-b") }) null else "free 参数不在白名单"
                "ps" -> if (args.all { it in PS_FLAGS || PKG.matches(it) || it.all(Char::isDigit) || it.all { c -> c.isLetter() || c == ',' } }) null
                else "ps 参数不在白名单"
                "top" -> checkTop(args)
                "ls" -> if (args.all { LS_FLAGS.matches(it) || (it.startsWith("/") && ".." !in it) }) null else "ls 只允许开关和绝对路径"
                "cat", "head", "tail", "wc" -> checkReadFile(bin, args)
                "dumpsys" -> checkDumpsys(args)
                "pm" -> checkPm(args)
                "cmd" -> checkCmd(args)
                "settings" -> checkSettings(args)
                "wm" -> if (args.size == 1 && args[0] in setOf("size", "density")) null
                else "wm 只允许无参数查询 `wm size` / `wm density`"
                "service" -> when {
                    args == listOf("list") -> null
                    args.size == 2 && args[0] == "check" && SVC_NAME.matches(args[1]) -> null
                    else -> "service 只允许 `service list` / `service check <服务>`（禁止 service call）"
                }
                else -> "命令「$bin」不在只读白名单内（只允许 getprop/dumpsys/pm list/settings get/ls/cat 等查询命令）"
            }
        }

        private fun checkTop(args: List<String>): String? {
            val i = args.indexOf("-n")
            if (i < 0 || args.getOrNull(i + 1) != "1") return "top 必须带 `-n 1`（只取一帧）"
            val rest = args.filterIndexed { idx, _ -> idx != i && idx != i + 1 }
            var k = 0
            while (k < rest.size) {
                when (rest[k]) {
                    "-b" -> k++
                    "-m" -> { if (rest.getOrNull(k + 1)?.all(Char::isDigit) != true) return "top -m 需要数字"; k += 2 }
                    else -> return "top 参数「${rest[k]}」不在白名单"
                }
            }
            return null
        }

        private fun checkReadFile(bin: String, args: List<String>): String? {
            var k = 0
            var files = 0
            while (k < args.size) {
                val a = args[k]
                when {
                    (bin == "head" || bin == "tail") && a == "-n" -> {
                        if (args.getOrNull(k + 1)?.all(Char::isDigit) != true) return "$bin -n 需要数字"
                        k += 2
                        continue
                    }
                    bin == "wc" && a in setOf("-l", "-c", "-w") -> Unit
                    a.startsWith("-") -> return "$bin 参数「$a」不在白名单"
                    else -> {
                        if (".." in a || READ_PATH_PREFIXES.none { a.startsWith(it) || a == it.trimEnd('/') }) {
                            return "$bin 只允许读取 /proc、/sys、/data/local/tmp 与 build.prop（拒绝：$a）"
                        }
                        files++
                    }
                }
                k++
            }
            return if (files == 0) "$bin 需要明确的文件路径" else null
        }

        private fun checkDumpsys(args: List<String>): String? {
            if (args.isEmpty()) return null
            if (args.size == 1 && args[0] == "-l") return null
            val svc = args[0]
            if (!SVC_NAME.matches(svc) || svc.startsWith("-")) return "dumpsys 服务名非法"
            val extra = args.drop(1)
            if (extra.isEmpty()) return null
            if (svc !in DUMPSYS_ARG_SERVICES) return "dumpsys $svc 只允许不带参数查询（带参数可能改变状态）"
            for (a in extra) {
                if (a.lowercase() in DUMPSYS_MUTATING_ARGS) return "dumpsys 参数「$a」可能改变系统状态"
                if (!(a in DUMPSYS_FLAGS || a in DUMPSYS_SECTIONS || PKG.matches(a))) return "dumpsys 参数「$a」不在白名单"
            }
            return null
        }

        private fun checkPm(args: List<String>): String? = when (args.firstOrNull()) {
            "list" -> {
                val target = args.getOrNull(1)
                when {
                    target !in PM_LIST_TARGETS -> "pm list 目标不在白名单"
                    args.drop(2).all { it in PM_LIST_FLAGS || it.all(Char::isDigit) || PKG.matches(it) || it.all { c -> c.isLetterOrDigit() || c == '.' || c == '_' } } -> null
                    else -> "pm list 参数不在白名单"
                }
            }
            "path", "dump" -> if (args.size == 2 && PKG.matches(args[1])) null else "pm ${args[0]} 只允许跟一个包名"
            else -> "pm 只允许 list / path / dump（其余子命令会安装、卸载、授权或清数据）"
        }

        private fun checkCmd(args: List<String>): String? {
            if (args.size >= 2 && args[0] == "package" && args[1] == "list") return checkPm(args.drop(1))
            if (args.size == 3 && args[0] == "package" && args[1] == "path" && PKG.matches(args[2])) return null
            return "cmd 只允许 `cmd package list ...` / `cmd package path <包名>`"
        }

        private fun checkSettings(args: List<String>): String? = when {
            args.size == 3 && args[0] == "get" && args[1] in SETTINGS_NS && SETTING_KEY.matches(args[2]) -> null
            args.size == 2 && args[0] == "list" && args[1] in SETTINGS_NS -> null
            else -> "settings 只允许 `settings get <system|secure|global> <键>` / `settings list <命名空间>`"
        }
    }

    private fun detectObfuscation(cmd: String): ShellVerdict.Blocked? {
        if (cmd.contains("$(") || cmd.contains('`')) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "禁止使用子 Shell 命令替换（\$(...) 或反引号）")
        }
        if (Regex("(^|[;|&\\s])eval(\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(cmd)) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "禁止使用 eval 动态执行")
        }
        if (Regex("(^|[;|&\\s])source(\\s|$)|(^|[;|&])\\s*\\.\\s+").containsMatchIn(cmd)) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "禁止使用 source/. 加载脚本")
        }
        if (Regex("(^|[;|&\\s])(/[^\\s]*/)?(ba|z|a|mk)?sh\\s+-[a-zA-Z]*c\\b").containsMatchIn(cmd)) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "禁止嵌套调用 sh -c / bash -c")
        }
        if (Regex("\\|\\s*(/[^\\s]*/)?(ba|z|a|mk)?sh\\b").containsMatchIn(cmd)) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "禁止通过管道将内容喂给 shell 执行")
        }
        if (Regex("\\bxargs\\b[^;|&\\n]*\\b(rm|rmdir|unlink|sh|bash|pm|am|settings|input)\\b").containsMatchIn(cmd)) {
            return ShellVerdict.Blocked(ShellBlockCategory.OBFUSCATED_SUBSHELL, "禁止通过 xargs 批量触发高危命令")
        }
        return null
    }

    private fun checkRedirection(segment: String): ShellVerdict.Blocked? {
        val m = Regex("(?:>>|>|1>|2>)\\s*([^\\s;|&]+)").findAll(segment)
        for (match in m) {
            val path = match.groupValues[1].trim('"', '\'')
            if (PROTECTED_WRITE_PREFIXES.any { path.startsWith(it) }) {
                return ShellVerdict.Blocked(
                    ShellBlockCategory.STORAGE_DESTRUCTION,
                    "禁止通过 Shell 重定向覆写受保护存储路径：$path",
                )
            }
        }
        return null
    }

    private fun evaluateTokens(tokens: List<String>): ShellVerdict.Blocked? {
        val bin = baseName(tokens[0]).lowercase()
        val args = tokens.drop(1)
        val argsLower = args.map { it.lowercase() }

        if (bin in DESTRUCTIVE_BINS) {
            return ShellVerdict.Blocked(ShellBlockCategory.STORAGE_DESTRUCTION, "禁止执行文件销毁/磁盘擦除命令：$bin")
        }
        if (bin == "find" && argsLower.any { it == "-delete" || it == "-exec" || it == "-execdir" || it == "-ok" }) {
            return ShellVerdict.Blocked(ShellBlockCategory.STORAGE_DESTRUCTION, "禁止在 find 中使用 -delete / -exec")
        }
        if (bin == "mv" && argsLower.any { it == "/dev/null" || it.startsWith("/sdcard") || it.startsWith("/storage/") }) {
            return ShellVerdict.Blocked(ShellBlockCategory.STORAGE_DESTRUCTION, "禁止移动或丢弃手机存储目录文件")
        }

        if (bin == "pm" && argsLower.firstOrNull() in PM_BLOCKED_SUBS) {
            return ShellVerdict.Blocked(ShellBlockCategory.PACKAGE_TAMPERING, "禁止通过 pm ${argsLower.firstOrNull()} 变更或删除应用")
        }

        if (bin == "settings" && argsLower.firstOrNull() in SETTINGS_BLOCKED_SUBS) {
            return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止通过 settings ${argsLower.firstOrNull()} 修改系统设置")
        }
        if (bin == "appops" && argsLower.firstOrNull() in APPOPS_BLOCKED_SUBS) {
            return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止通过 appops 修改应用权限")
        }
        if (bin == "device_config" && argsLower.firstOrNull() in SETTINGS_BLOCKED_SUBS) {
            return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止修改 device_config 系统配置")
        }
        if (bin == "dpm" || bin == "locksettings") {
            return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止调用 $bin 修改设备管理或锁屏策略")
        }
        if (bin == "setprop") {
            val key = argsLower.firstOrNull().orEmpty()
            if (key.startsWith("persist.") || key.startsWith("sys.") || key.startsWith("ctl.")) {
                return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止通过 setprop 修改系统属性：$key")
            }
        }

        if (bin == "cmd") {
            val service = argsLower.firstOrNull().orEmpty()
            val sub = argsLower.getOrNull(1).orEmpty()
            if (service == "package" && sub in PM_BLOCKED_SUBS) {
                return ShellVerdict.Blocked(ShellBlockCategory.PACKAGE_TAMPERING, "禁止通过 cmd package $sub 变更应用或权限")
            }
            if (service == "appops" && sub in APPOPS_BLOCKED_SUBS) {
                return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止通过 cmd appops 修改权限")
            }
            if (service in CMD_SYSTEM_MUTATION_SERVICES && sub != "list" && sub != "get" && sub != "status") {
                return ShellVerdict.Blocked(ShellBlockCategory.SYSTEM_POLICY_MUTATION, "禁止通过 cmd $service 修改系统安全策略")
            }
            if (service in TELECOM_SERVICES) {
                return ShellVerdict.Blocked(ShellBlockCategory.TELECOM_ABUSE, "禁止通过 cmd $service 调用短信或电话服务")
            }
        }

        if (bin == "telecom") {
            return ShellVerdict.Blocked(ShellBlockCategory.TELECOM_ABUSE, "禁止调用 telecom 电话服务命令")
        }
        if (bin == "service" && argsLower.firstOrNull() == "call") {
            val svcName = argsLower.getOrNull(1).orEmpty()
            if (svcName in SERVICE_CALL_BLOCKED) {
                return ShellVerdict.Blocked(ShellBlockCategory.TELECOM_ABUSE, "禁止通过 service call $svcName 直接调用系统底层 Binder")
            }
        }
        if (bin == "am") {
            val sub = argsLower.firstOrNull().orEmpty()
            if (sub == "broadcast") {
                return ShellVerdict.Blocked(ShellBlockCategory.TELECOM_ABUSE, "禁止通过 am broadcast 发送系统广播")
            }
            if (sub in AM_START_SUBS) {
                val joined = argsLower.joinToString(" ")
                if (AM_BLOCKED_PATTERNS.any { it in joined }) {
                    return ShellVerdict.Blocked(ShellBlockCategory.TELECOM_ABUSE, "禁止通过 am $sub 发起高危 Intent 调用")
                }
            }
        }

        if (bin in INPUT_BYPASS_BINS) {
            return ShellVerdict.Blocked(ShellBlockCategory.INPUT_GATE_BYPASS, "禁止使用 $bin 绕过屏幕安全网关直接注入输入")
        }

        if (bin in POWER_ROOT_BINS) {
            return ShellVerdict.Blocked(ShellBlockCategory.DEVICE_POWER_OR_ROOT, "禁止执行设备电源/挂载/提权命令：$bin")
        }
        if (bin == "svc" && argsLower.firstOrNull() in SVC_BLOCKED_SUBS) {
            return ShellVerdict.Blocked(ShellBlockCategory.DEVICE_POWER_OR_ROOT, "禁止通过 svc ${argsLower.firstOrNull()} 变更硬件或电源状态")
        }

        return null
    }

    private fun splitSegments(cmd: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaped = false
        var i = 0
        while (i < cmd.length) {
            val ch = cmd[i]
            if (escaped) {
                cur.append(ch)
                escaped = false
                i++
                continue
            }
            if (ch == '\\' && !inSingle) {
                escaped = true
                cur.append(ch)
                i++
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
                cur.append(ch)
                i++
                continue
            }
            if (ch == '"' && !inSingle) {
                inDouble = !inDouble
                cur.append(ch)
                i++
                continue
            }
            if (!inSingle && !inDouble) {
                if (ch == ';' || ch == '\n' || ch == '\r') {
                    out += cur.toString()
                    cur.setLength(0)
                    i++
                    continue
                }
                if (ch == '&' && i + 1 < cmd.length && cmd[i + 1] == '&') {
                    out += cur.toString()
                    cur.setLength(0)
                    i += 2
                    continue
                }
                if (ch == '|') {
                    out += cur.toString()
                    cur.setLength(0)
                    i += if (i + 1 < cmd.length && cmd[i + 1] == '|') 2 else 1
                    continue
                }
            }
            cur.append(ch)
            i++
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    private fun tokenize(segment: String): List<String> {
        val tokens = ArrayList<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaped = false
        for (ch in segment) {
            if (escaped) {
                cur.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\' && !inSingle) {
                escaped = true
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
                continue
            }
            if (ch == '"' && !inSingle) {
                inDouble = !inDouble
                continue
            }
            if (!inSingle && !inDouble && ch.isWhitespace()) {
                if (cur.isNotEmpty()) {
                    tokens += cur.toString()
                    cur.setLength(0)
                }
                continue
            }
            cur.append(ch)
        }
        if (cur.isNotEmpty()) tokens += cur.toString()
        return tokens
    }

    private fun unwrapLeadingEnvAndWrappers(tokens: List<String>): List<String> {
        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (ENV_ASSIGN_REGEX.matches(tok)) {
                idx++
                continue
            }
            val b = baseName(tok).lowercase()
            if (b in WRAPPER_BINS) {
                idx++
                // Skip simple short flags like `env -i` or `nice -n 10`
                while (idx < tokens.size && tokens[idx].startsWith("-")) {
                    val flag = tokens[idx]
                    idx++
                    if ((flag == "-n" || flag == "-u") && idx < tokens.size) idx++
                }
                continue
            }
            break
        }
        return if (idx >= tokens.size) emptyList() else tokens.subList(idx, tokens.size)
    }

    private fun baseName(token: String): String = token.substringAfterLast('/')
}
