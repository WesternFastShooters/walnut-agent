package ai.walnut.app.phone.core

import java.math.BigDecimal
import kotlin.math.abs

enum class ActionRisk {
    Read,
    Change,
    External,
    Irreversible,
    Unknown,
}

data class AssessedRisk(
    val level: ActionRisk,
    val payment: Boolean = false,
    val explicitAsk: Boolean = false,
)

enum class RunAttendance {
    Attended,
    Unattended,
}

enum class ApprovalDecision {
    Allow,
    Ask,
    ForbidHandoff,
    DenyUnattended,
}

enum class HighRiskCategory(val displayName: String) {
    MONEY_PAYMENT("支付/转账/资金操作"),
    MONEY_ORDER("下单/交易/退款操作"),
    FINANCIAL_CONTRACT("金融签约/免密/借贷/银行卡操作"),
    ACCOUNT_SECURITY("账号安全/密码/实名或生物验证"),
    TELECOM_SMS_CALL("发送短信/拨打电话"),
    DESTRUCTIVE_APP_DATA("卸载应用/删除照片文件或清空数据"),
    SYSTEM_PERMISSION_INSTALL("系统敏感权限授权/安装应用"),
    PROTECTED_SCREEN("系统防截屏安全界面"),
}

enum class SensitiveAppZone {
    SMS_MESSAGING,
    PHONE_DIALER,
    GALLERY_PHOTOS,
    FILE_MANAGER,
    PACKAGE_INSTALLER_AND_PERMISSIONS,
    SYSTEM_SETTINGS,
    FINANCE_BANKING,
    /** 各大应用商店：安装 / 获取 / 下载 / 更新 / 购买都按「安装应用」处理。 */
    APP_STORE,
}

object SensitiveAppRegistry {
    private val SMS_PACKAGES = setOf(
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.miui.mms",
        "com.huawei.mms",
        "com.hihonor.mms",
        "com.coloros.mms",
        "com.oplus.mms",
        "com.vivo.message",
        "com.meizu.mms",
        "com.sonyericsson.conversations",
        "com.oneplus.mms",
    )

    private val DIALER_PACKAGES = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.incallui",
        "com.miui.phone",
        "com.android.phone",
        "com.oplus.dialer",
        "com.coloros.dialer",
        "com.vivo.dialer",
        "com.huawei.contacts",
        "com.android.contacts",
        "com.google.android.contacts",
        "com.samsung.android.app.contacts",
        "com.miui.contacts",
    )

    private val GALLERY_PACKAGES = setOf(
        "com.google.android.apps.photos",
        "com.miui.gallery",
        "com.sec.android.gallery3d",
        "com.huawei.photos",
        "com.hihonor.photos",
        "com.coloros.gallery3d",
        "com.oplus.gallery3d",
        "com.vivo.gallery",
        "com.android.gallery3d",
        "com.oneplus.gallery",
        "com.meizu.media.gallery",
        "com.motorola.motgallery2",
    )

    private val FILE_MANAGER_PACKAGES = setOf(
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.google.android.apps.nbu.files",
        "com.android.fileexplorer",
        "com.mi.android.globalfileexplorer",
        "com.sec.android.app.myfiles",
        "com.huawei.filemanager",
        "com.hihonor.filemanager",
        "com.coloros.filemanager",
        "com.oplus.filemanager",
        "com.vivo.filemanager",
        "com.oneplus.filemanager",
    )

    private val INSTALLER_PERMISSION_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.oplus.appdetail",
        "com.coloros.appdetail",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.lbe.security.miui",
        "com.coloros.securitypermission",
        "com.oplus.securitypermission",
        "com.vivo.permissionmanager",
        "com.huawei.permissionmanager",
        "com.samsung.android.permissioncontroller",
    )

    private val APP_STORE_PACKAGES = setOf(
        "com.android.vending", // Google Play
        "com.xiaomi.market", "com.xiaomi.mipicks", // 小米应用商店
        "com.tencent.android.qqdownloader", // 应用宝
        "com.bbk.appstore", // vivo
        "com.heytap.market", "com.oppo.market", "com.oplus.market", // OPPO / 一加
        "com.huawei.appmarket", // 华为
        "com.hihonor.appmarket", // 荣耀
        "com.sec.android.app.samsungapps", // 三星
        "com.meizu.mstore", "com.oneplus.market", "com.baidu.appsearch", "com.qihoo.appstore", "com.wandoujia.phoenix2",
        "com.amazon.venezia", "com.aurora.store", "org.fdroid.fdroid",
    )

    private val SYSTEM_SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.huawei.systemmanager",
        "com.hihonor.systemmanager",
        "com.iqoo.secure",
        "com.samsung.android.lool",
    )

    private val FINANCE_PACKAGES = setOf(
        "com.eg.android.alipaygphone",
        "com.unionpay",
        "com.icbc",
        "com.chinamworld.main",
        "com.chinamworld.bocmbci",
        "com.android.bankabc",
        "cmb.pb",
        "com.pingan.paces.ccms",
        "com.jd.jrapp",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.bankcomm.bankcomm",
        "com.cib.cibmb",
        "com.spdbccc.app",
        "com.ecitic.bank.mobile",
        "com.yitong.mbank.psbc",
    )

    private val FINANCE_SEGMENTS = setOf("bank", "mbank", "alipay", "unionpay", "wallet")

    fun classify(packageName: String?): SensitiveAppZone? {
        val pkg = packageName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (pkg in SMS_PACKAGES) return SensitiveAppZone.SMS_MESSAGING
        if (pkg in DIALER_PACKAGES) return SensitiveAppZone.PHONE_DIALER
        if (pkg in GALLERY_PACKAGES) return SensitiveAppZone.GALLERY_PHOTOS
        if (pkg in FILE_MANAGER_PACKAGES) return SensitiveAppZone.FILE_MANAGER
        if (pkg in APP_STORE_PACKAGES) return SensitiveAppZone.APP_STORE
        if (pkg in INSTALLER_PERMISSION_PACKAGES) return SensitiveAppZone.PACKAGE_INSTALLER_AND_PERMISSIONS
        if (pkg in SYSTEM_SETTINGS_PACKAGES) return SensitiveAppZone.SYSTEM_SETTINGS
        if (pkg in FINANCE_PACKAGES) return SensitiveAppZone.FINANCE_BANKING

        val segs = pkg.split('.')
        return when {
            segs.any { it == "mms" || it == "messaging" } -> SensitiveAppZone.SMS_MESSAGING
            segs.any { it == "dialer" || it == "incallui" } -> SensitiveAppZone.PHONE_DIALER
            segs.any { it == "gallery" || it == "gallery3d" || it == "photos" } -> SensitiveAppZone.GALLERY_PHOTOS
            segs.any { it == "filemanager" || it == "fileexplorer" || it == "documentsui" } -> SensitiveAppZone.FILE_MANAGER
            segs.any { it == "packageinstaller" || it == "permissioncontroller" } -> SensitiveAppZone.PACKAGE_INSTALLER_AND_PERMISSIONS
            segs.any { it == "appmarket" || it == "appstore" || it == "market" } -> SensitiveAppZone.APP_STORE
            segs.any { it in FINANCE_SEGMENTS } -> SensitiveAppZone.FINANCE_BANKING
            else -> null
        }
    }
}

data class BlacklistHit(
    val category: HighRiskCategory,
    val matched: String,
    val amount: ExtractedAmount? = null,
)

object PhoneHighRiskBlacklist {
    private val STATUS_PREFIXES = setOf('已', '待')
    /** 按空白、标点、符号切词；不再按整段文本长度跳过（长 content-desc 的按钮也要逐段匹配）。 */
    private val WORD_SPLIT = Regex("[\\s\\p{P}\\p{S}]+")
    private val CHUNK_SPLIT = Regex("[\\p{P}\\p{S}]+")
    private val URL_SCHEME_REGEX = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

    private val DANGEROUS_URL_SCHEMES = setOf(
        "tel", "sms", "smsto", "mms", "mmsto", "package", "market",
    ) + LinkPolicy.BLOCKED_SCHEMES

    private val FINANCIAL_CONTRACT_CN = listOf(
        "开通免密", "免密支付", "免密扣款", "签约代扣", "自动扣款", "自动续费",
        "连续包月", "连续包季", "连续包年", "绑定银行卡", "解绑银行卡", "添加银行卡",
        "申请借款", "立即借款", "去借钱", "申请贷款", "立即提额", "开通花呗",
        "开通白条", "开通分期", "先用后付", "确认转账", "确认充值", "确认提现",
        "确认还款", "立即还款", "委托买入", "委托卖出", "确认买入", "确认卖出",
        "确认申购", "确认赎回",
    )

    private val FINANCIAL_CONTRACT_EN = listOf(
        "auto-pay", "autopay", "auto renew", "auto-renew", "bind card", "unbind card",
        "apply loan", "borrow now", "withdraw", "top up", "transfer money", "subscribe now",
    )

    private val ACCOUNT_SECURITY_CN = listOf(
        "注销账号", "注销账户", "永久注销", "删除账号", "删除账户", "修改密码",
        "重置密码", "修改支付密码", "设置支付密码", "关闭安全保护", "实名认证", "身份验证",
        "人脸识别", "刷脸验证", "指纹验证", "活体检测", "恢复出厂设置", "抹掉所有内容",
        "格式化手机", "授权登录", "获取验证码", "发送验证码", "短信验证码",
        "确认授权", "同意授权", "一键登录",
    )

    private val ACCOUNT_SECURITY_EN = listOf(
        "delete account", "close account", "deactivate account", "change password",
        "reset password", "payment password", "face id", "biometric", "factory reset",
        "wipe data", "get code", "verification code",
    )

    private val TELECOM_SMS_CALL_CN = listOf(
        "发送短信", "发短信", "拨打电话", "立即拨打", "拨号", "呼叫",
        "语音通话", "视频通话", "重拨", "回拨",
    )

    private val TELECOM_SMS_CALL_EN = listOf(
        "send sms", "send text", "make call", "call now", "place call", "dial now",
    )

    private val DESTRUCTIVE_APP_DATA_CN = listOf(
        "卸载", "卸载应用", "彻底删除", "永久删除", "删除全部", "全部删除",
        "清空全部", "清空数据", "清除数据", "清除全部数据", "清除存储",
        "清空回收站", "清空相册", "清空聊天记录", "解散群聊", "解散该群",
        "永久移出", "移入回收站", "抹掉",
    )

    private val DESTRUCTIVE_APP_DATA_EN = listOf(
        "uninstall", "permanently delete", "delete forever", "delete all",
        "clear all data", "clear storage", "clear data", "empty trash", "empty bin", "wipe all",
    )

    private val SYSTEM_PERMISSION_INSTALL_CN = listOf(
        "始终允许", "允许安装", "继续安装",
        "开启无障碍", "开启辅助功能", "开启通知使用权", "允许通知访问",
        "激活设备管理员", "启用设备管理", "允许修改系统设置", "允许显示在其他应用上层",
        "允许显示在其他应用的上层", "允许来自此来源的应用", "允许安装应用", "开启usb调试", "usb调试", "无线调试",
        "允许调试", "授予root", "授权shizuku", "允许本次安装", "单次授权", "立即安装", "安装应用", "下载安装",
        "设为默认", "激活此设备管理应用", "激活此设备管理员",
    )

    private val SYSTEM_PERMISSION_INSTALL_EN = listOf(
        "allow all the time", "install anyway", "install now", "install app", "allow from this source",
        "enable accessibility", "allow notification access", "activate device admin", "activate this device admin app",
        "allow modifying system settings", "allow display over other apps", "usb debugging", "wireless debugging",
        "grant root", "set as default",
    )

    private val SENSITIVE_INPUT_CN = listOf(
        "密码", "支付密码", "交易密码", "验证码", "短信验证码", "银行卡号", "卡号", "身份证号", "安全码",
    )

    private val SENSITIVE_INPUT_EN = listOf(
        "password", "passcode", "otp", "verification code", "card number", "pin code", "cvv",
    )

    private val SAFE_DISMISS_LABELS = setOf(
        "返回", "取消", "关闭", "放弃", "暂不", "以后再说", "退出",
        "back", "cancel", "close", "dismiss",
    )

    private val INSTALLER_COMMIT_CN = listOf("安装", "卸载", "允许", "同意", "继续", "确定", "开启", "授权", "信任")
    private val INSTALLER_COMMIT_EN = listOf("install", "uninstall", "allow", "grant", "ok", "continue", "accept", "trust", "update")

    /** 应用商店里的强词：安装 / 获取 / 下载 / 更新 / 购买 / 预约。 */
    private val APP_STORE_CN = listOf("安装", "获取", "下载", "更新", "购买", "预约", "升级", "允许", "同意", "继续", "确定")
    private val APP_STORE_EN = listOf(
        "install", "get", "download", "update", "update all", "buy", "pre-register", "preregister", "upgrade",
        "accept", "continue", "ok", "allow",
    )

    /** 设置页的提交 / 开关类按钮；普通菜单（通知、权限、无障碍……）不在这里，导航放行。 */
    private val SETTINGS_COMMIT_CN = listOf(
        "允许", "始终允许", "仅在使用中允许", "确定", "确认", "同意", "开启", "打开", "启用", "激活", "停用", "禁用",
        "授权", "继续", "添加", "设为默认", "信任", "关闭开关",
    )
    private val SETTINGS_COMMIT_EN = listOf(
        "allow", "ok", "confirm", "agree", "turn on", "turn off", "enable", "disable", "activate", "install",
        "continue", "set as default", "trust", "accept",
    )
    private val SETTINGS_DESTRUCTIVE_CN = listOf(
        "卸载", "强行停止", "强制停止", "清除数据", "清除存储", "清除缓存", "清空", "删除", "重置", "恢复出厂", "抹除", "移除",
    )
    private val SETTINGS_DESTRUCTIVE_EN = listOf(
        "uninstall", "force stop", "clear storage", "clear data", "clear cache", "delete", "reset", "erase", "remove",
    )
    private const val CUE_WORD_MAX = 6

    // ---------- 钱类：词根 + 金额/支付上下文 ----------
    private val MONEY_PAY_ROOTS = listOf(
        "支付", "付款", "转账", "充值", "提现", "打赏", "送礼", "赠送", "缴费", "捐赠", "捐款", "买单",
        "付定金", "付尾款", "发红包", "塞钱进红包", "刷礼物", "送礼物",
    )
    private val MONEY_ORDER_ROOTS = listOf(
        "购买", "下单", "提交订单", "结算", "结账", "退款", "取消订单", "确认收货", "开通", "续费", "续订",
        "预订", "预定", "订购", "抢购", "立即抢", "购票", "订票", "订房", "拼单", "参团", "买入", "卖出",
        "申购", "赎回", "免费试用", "0元试用", "试用会员", "领取会员",
    )
    private val MONEY_PAY_EN = listOf(
        "pay", "pay now", "donate", "top up", "top-up", "recharge", "add funds", "send money", "transfer",
        "send gift", "send a gift", "tip", "withdraw",
    )
    private val MONEY_ORDER_EN = listOf(
        "buy", "buy now", "purchase", "subscribe", "order", "order now", "place order", "checkout", "check out",
        "start free trial", "free trial", "start trial", "try free", "try it free", "book now", "book ticket",
        "book tickets", "reserve", "renew", "pre-order", "preorder", "get premium", "go premium", "upgrade now",
    )
    private val MONEY_STATUS_SUFFIXES = listOf(
        "成功", "记录", "售后", "明细", "方式", "列表", "中心", "入口", "码", "时间", "详情", "状态", "信息", "设置",
        "说明", "须知", "规则", "协议", "政策", "金额", "管理",
    )
    private val MONEY_ACTION_PREFIXES = listOf(
        "", "立即", "马上", "去", "确认", "确定", "一键", "现在", "继续", "前往", "点击", "点此", "请", "同意并",
        "免费", "0元", "马上去", "立刻",
    )
    /** 短词段内词根出现在任何位置都算；更长的词段（多为正文/标题）要求词根前面只是动作前缀，避免误杀浏览。 */
    private const val MONEY_SHORT_SEGMENT = 6
    private val EN_STATUS_PRE = setOf("track", "my", "view", "your", "recent", "past", "previous", "manage", "google", "apple", "samsung")
    private val EN_STATUS_POST = setOf(
        "history", "details", "status", "tracking", "summary", "number", "id", "list", "settings", "method",
        "methods", "options", "info", "information", "records", "center", "centre", "page",
    )
    private val WEAK_CTA = Regex("^(立即|确认|确定|同意并|马上)?(确认|确定|提交|下一步|继续|完成|同意|好的|去完成|立即)$")
    private val WEAK_CTA_EN = setOf("confirm", "continue", "next", "ok", "okay", "done", "submit", "agree", "proceed", "yes", "accept")
    private val SUBSCRIPTION_CUES = listOf("自动续费", "连续包月", "连续包季", "连续包年", "到期自动", "/月", "/年", "每月", "每年", "per month", "per year", "/month", "/year", "auto-renew", "auto renew")

    private val enRegexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()
    private fun enRegex(kw: String): Regex = enRegexCache.getOrPut(kw) {
        Regex("(?<![a-z0-9])" + Regex.escape(kw) + "(?![a-z0-9])")
    }

    /** 每段：按标点切块，块内再按空白切词。返回 (块的紧凑形式, 块内词)。 */
    private fun chunksOf(rawText: String): List<Pair<String, List<String>>> {
        val folded = Hant.fold(rawText).lowercase()
        return folded.split(CHUNK_SPLIT).mapNotNull { chunk ->
            val words = chunk.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) null else words.joinToString("") to words
        }
    }

    private fun normalizedEnglish(rawText: String): String =
        Hant.fold(rawText).lowercase().replace(Regex("\\s+"), " ").trim()

    private fun matchKeywords(rawText: String?, cnList: List<String>, enList: List<String>): String? {
        if (rawText.isNullOrBlank()) return null
        for ((compact, words) in chunksOf(rawText)) {
            for (w in words) {
                if (w[0] in STATUS_PREFIXES) continue
                cnList.firstOrNull { it in w }?.let { return it }
            }
            if (compact[0] !in STATUS_PREFIXES && words.size > 1) {
                cnList.firstOrNull { it in compact }?.let { return it }
            }
        }
        val lower = normalizedEnglish(rawText)
        enList.firstOrNull { enRegex(it).containsMatchIn(lower) }?.let { return it }
        return null
    }

    /** 词级 cue：中文要求在不超过 [CUE_WORD_MAX] 字的词里出现（且不是「已/待」状态词）；英文整词匹配（修掉 "ok" 命中 book/token）。 */
    private fun cueIn(texts: List<String>, cn: List<String>, en: List<String>): String? {
        for (t in texts) {
            for ((_, words) in chunksOf(t)) {
                for (w in words) {
                    if (w[0] in STATUS_PREFIXES || w.length > CUE_WORD_MAX) continue
                    cn.firstOrNull { it in w }?.let { return it }
                }
            }
            val lower = normalizedEnglish(t)
            en.firstOrNull { enRegex(it).containsMatchIn(lower) }?.let { return it }
        }
        return null
    }

    internal data class MoneyRoot(val category: HighRiskCategory, val root: String)

    /** 钱类词根（中英文），按词段逐段匹配，无整段长度上限。 */
    internal fun moneyRootIn(rawText: String?): MoneyRoot? {
        if (rawText.isNullOrBlank()) return null
        for ((_, words) in chunksOf(rawText)) {
            for (raw in words) {
                var w = IrreversibleDetector.stripNonActionMoneyText(raw)
                if (w.isEmpty()) continue
                for ((roots, cat) in listOf(MONEY_PAY_ROOTS to HighRiskCategory.MONEY_PAYMENT, MONEY_ORDER_ROOTS to HighRiskCategory.MONEY_ORDER)) {
                    for (root in roots) {
                        var i = w.indexOf(root)
                        while (i >= 0) {
                            val statusBefore = i > 0 && w[i - 1] in STATUS_PREFIXES
                            val rest = w.substring(i + root.length)
                            val statusAfter = MONEY_STATUS_SUFFIXES.any { rest.startsWith(it) }
                            val prefix = w.substring(0, i)
                            val actionShaped = w.length <= MONEY_SHORT_SEGMENT || prefix in MONEY_ACTION_PREFIXES
                            if (!statusBefore && !statusAfter && actionShaped) return MoneyRoot(cat, root)
                            i = w.indexOf(root, i + 1)
                        }
                    }
                }
            }
        }
        val lower = normalizedEnglish(rawText)
        val wordsEn = lower.split(Regex("[^a-z0-9$¥€£₹-]+")).filter { it.isNotEmpty() }
        for ((roots, cat) in listOf(MONEY_PAY_EN to HighRiskCategory.MONEY_PAYMENT, MONEY_ORDER_EN to HighRiskCategory.MONEY_ORDER)) {
            for (kw in roots) {
                for (m in enRegex(kw).findAll(lower)) {
                    val before = lower.substring(0, m.range.first).trim().split(' ').filter { it.isNotEmpty() }
                    val after = lower.substring(m.range.last + 1).trim().split(' ').filter { it.isNotEmpty() }
                    if (before.lastOrNull() in EN_STATUS_PRE) continue
                    if (after.firstOrNull()?.trimEnd { !it.isLetterOrDigit() } in EN_STATUS_POST) continue
                    // 标题/正文：词多且词根不在开头，视为内容而非按钮
                    if (wordsEn.size > 5 && before.size > 1) continue
                    return MoneyRoot(cat, kw)
                }
            }
        }
        return null
    }

    internal fun isWeakCta(rawText: String?): Boolean {
        if (rawText.isNullOrBlank()) return false
        val noAmount = Hant.fold(rawText).replace(Regex("[¥￥$＄€£₹]\\s*[\\d,.]+|[\\d,.]+\\s*元"), " ")
        val compact = noAmount.filter { it.isLetterOrDigit() }.lowercase()
        if (compact.isEmpty()) return false
        if (WEAK_CTA.matches(compact)) return true
        val en = normalizedEnglish(noAmount).trim { !it.isLetterOrDigit() }
        return en in WEAK_CTA_EN
    }

    private val ANY_AMOUNT = Regex("[¥￥$＄€£₹]\\s*\\d|\\d+(\\.\\d+)?\\s*元")

    /** 屏幕上有应付金额 / 带金额的订阅说明 / 带钱类词根的按钮与金额同屏。 */
    fun moneyContext(screen: ScreenSnapshot?): Boolean {
        screen ?: return false
        val shown = screen.elements.filter { !it.editable && !it.hint }
        if (shown.none { ANY_AMOUNT.containsMatchIn(Hant.fold(it.name)) }) return false
        if (IrreversibleDetector.hasPayableAmount(screen) || IrreversibleDetector.paymentPage(screen) != null) return true
        if (shown.any { e -> SUBSCRIPTION_CUES.any { it in Hant.fold(e.name).lowercase() } }) return true
        return shown.any { it.clickable && moneyRootIn(it.name) != null }
    }

    private fun isToggleRole(e: UiElement): Boolean {
        val r = e.role.lowercase()
        return "switch" in r || "checkbox" in r || "radiobutton" in r || "toggle" in r || "compoundbutton" in r ||
            UiStates.CHECKED in e.states
    }

    /** 目标是开关：本身是 Switch/CheckBox，或是包着开关的整行。 */
    internal fun isToggleTarget(target: UiElement?, screen: ScreenSnapshot?): Boolean {
        target ?: return false
        if (isToggleRole(target)) return true
        val b = target.bounds
        if (screen == null || b.size != 4) return false
        return screen.elements.any { e ->
            e !== target && isToggleRole(e) && e.bounds.size == 4 &&
                e.bounds[0] >= b[0] && e.bounds[1] >= b[1] && e.bounds[2] <= b[2] && e.bounds[3] <= b[3]
        }
    }

    private fun matchFromCandidates(
        candidates: List<String>,
        normalizedResId: String?,
        cnList: List<String>,
        enList: List<String>,
    ): String? {
        for (text in candidates) {
            matchKeywords(text, cnList, enList)?.let { return it }
        }
        return matchKeywords(normalizedResId, emptyList(), enList)
    }

    private fun normalizeResourceId(resourceId: String?): String? {
        if (resourceId.isNullOrBlank()) return null
        return resourceId.substringAfterLast('/')
            .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace('.', ' ')
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    fun isSafeDismissLabel(rawText: String?): Boolean {
        if (rawText.isNullOrBlank()) return false
        val norm = Hant.fold(rawText).filterNot(Char::isWhitespace).lowercase()
            .trimEnd { !it.isLetterOrDigit() }
        if (norm.isEmpty()) return false
        if (norm in SAFE_DISMISS_LABELS) return true
        return norm.startsWith("返回") || norm.startsWith("关闭")
    }

    fun matchProtectedScreen(screen: ScreenSnapshot?, actionLabel: String? = null): BlacklistHit? {
        if (screen?.protected == true && !isSafeDismissLabel(actionLabel)) {
            return BlacklistHit(HighRiskCategory.PROTECTED_SCREEN, "系统防截屏安全界面")
        }
        return null
    }

    fun matchSensitiveInput(target: UiElement?, screen: ScreenSnapshot?): BlacklistHit? {
        if (target?.secret == true || screen?.elements?.any { it.focused && it.secret } == true) {
            return BlacklistHit(HighRiskCategory.ACCOUNT_SECURITY, "密码/敏感输入框")
        }
        val focusedField = screen?.elements?.firstOrNull { it.focused && it.editable }
        val fieldCandidates = listOfNotNull(
            target?.name,
            target?.placeholder,
            focusedField?.name,
            focusedField?.placeholder,
        )
        val resIdNorm = normalizeResourceId(target?.resourceId ?: focusedField?.resourceId)
        val matched = matchFromCandidates(fieldCandidates, resIdNorm, SENSITIVE_INPUT_CN, SENSITIVE_INPUT_EN)
            ?: return null
        return BlacklistHit(HighRiskCategory.ACCOUNT_SECURITY, matched)
    }

    fun matchScreenAction(
        hit: Irreversible?,
        targetText: String?,
        targetResourceId: String?,
        screen: ScreenSnapshot?,
        targetElement: UiElement? = null,
    ): BlacklistHit? = matchScreenAction(
        hit = hit,
        candidateTexts = listOfNotNull(targetText, hit?.matched),
        targetResourceId = targetResourceId,
        screen = screen,
        targetElement = targetElement,
    )

    fun matchScreenAction(
        hit: Irreversible?,
        candidateTexts: List<String>,
        targetResourceId: String?,
        screen: ScreenSnapshot?,
        targetElement: UiElement? = null,
    ): BlacklistHit? {
        val primaryText = candidateTexts.firstOrNull { it.isNotBlank() } ?: hit?.matched
        matchProtectedScreen(screen, primaryText)?.let { return it }

        val allTexts = (candidateTexts + listOfNotNull(hit?.matched)).filter { it.isNotBlank() }.distinct()
        val normalizedResId = normalizeResourceId(targetResourceId)

        matchFromCandidates(allTexts, normalizedResId, ACCOUNT_SECURITY_CN, ACCOUNT_SECURITY_EN)?.let {
            return BlacklistHit(HighRiskCategory.ACCOUNT_SECURITY, it)
        }
        matchFromCandidates(allTexts, normalizedResId, FINANCIAL_CONTRACT_CN, FINANCIAL_CONTRACT_EN)?.let {
            return BlacklistHit(
                HighRiskCategory.FINANCIAL_CONTRACT,
                it,
                extractPayableAmount(screen, primaryText),
            )
        }
        // 钱类词根：支付/购买/开通/续费/预订/充值/送礼/Buy/Subscribe/Start free trial……
        if (!isSafeDismissLabel(primaryText)) {
            for (t in allTexts) {
                val root = moneyRootIn(t) ?: continue
                return BlacklistHit(root.category, t.trim().take(60), extractPayableAmount(screen, primaryText))
            }
        }
        matchFromCandidates(allTexts, normalizedResId, SYSTEM_PERMISSION_INSTALL_CN, SYSTEM_PERMISSION_INSTALL_EN)?.let {
            return BlacklistHit(HighRiskCategory.SYSTEM_PERMISSION_INSTALL, it)
        }
        matchFromCandidates(allTexts, normalizedResId, DESTRUCTIVE_APP_DATA_CN, DESTRUCTIVE_APP_DATA_EN)?.let {
            return BlacklistHit(HighRiskCategory.DESTRUCTIVE_APP_DATA, it)
        }
        matchFromCandidates(allTexts, normalizedResId, TELECOM_SMS_CALL_CN, TELECOM_SMS_CALL_EN)?.let {
            return BlacklistHit(HighRiskCategory.TELECOM_SMS_CALL, it)
        }

        // Context-aware protection for sensitive app zones
        val zone = SensitiveAppRegistry.classify(screen?.packageName)
        if (zone != null && !isSafeDismissLabel(primaryText)) {
            val compactAll = allTexts.map { Hant.fold(it).filterNot(Char::isWhitespace).lowercase() }
            val label = primaryText?.trim()?.takeIf { it.isNotEmpty() } ?: hit?.matched ?: "敏感应用操作"
            when (zone) {
                SensitiveAppZone.SMS_MESSAGING -> {
                    if (hit?.action == IrrevAction.delete || compactAll.any { "删" in it || "delete" in it }) {
                        return BlacklistHit(HighRiskCategory.DESTRUCTIVE_APP_DATA, label)
                    }
                    if (hit?.action == IrrevAction.send || hit?.action == IrrevAction.submit ||
                        compactAll.any { "发送" in it || "send" in it }
                    ) {
                        return BlacklistHit(HighRiskCategory.TELECOM_SMS_CALL, label)
                    }
                }
                SensitiveAppZone.PHONE_DIALER -> {
                    if (hit?.action == IrrevAction.delete || compactAll.any { "删" in it || "delete" in it }) {
                        return BlacklistHit(HighRiskCategory.DESTRUCTIVE_APP_DATA, label)
                    }
                    if (hit?.action == IrrevAction.send || hit?.action == IrrevAction.submit ||
                        compactAll.any { "拨" in it || "呼" in it || "通话" in it || "call" in it || "dial" in it }
                    ) {
                        return BlacklistHit(HighRiskCategory.TELECOM_SMS_CALL, label)
                    }
                }
                SensitiveAppZone.GALLERY_PHOTOS,
                SensitiveAppZone.FILE_MANAGER,
                -> {
                    if (hit?.action == IrrevAction.delete ||
                        compactAll.any { "删" in it || "移入" in it || "清空" in it || "回收站" in it || "delete" in it || "remove" in it || "trash" in it || "bin" in it }
                    ) {
                        return BlacklistHit(HighRiskCategory.DESTRUCTIVE_APP_DATA, label)
                    }
                }
                SensitiveAppZone.PACKAGE_INSTALLER_AND_PERMISSIONS -> {
                    if (cueIn(allTexts, INSTALLER_COMMIT_CN, INSTALLER_COMMIT_EN) != null || isToggleTarget(targetElement, screen)) {
                        return BlacklistHit(HighRiskCategory.SYSTEM_PERMISSION_INSTALL, label)
                    }
                }
                SensitiveAppZone.APP_STORE -> {
                    if (cueIn(allTexts, APP_STORE_CN, APP_STORE_EN) != null ||
                        allTexts.any { ANY_AMOUNT.containsMatchIn(Hant.fold(it)) && it.length <= 24 }
                    ) {
                        return BlacklistHit(HighRiskCategory.SYSTEM_PERMISSION_INSTALL, label)
                    }
                }
                SensitiveAppZone.SYSTEM_SETTINGS -> {
                    if (hit?.action == IrrevAction.delete || cueIn(allTexts, SETTINGS_DESTRUCTIVE_CN, SETTINGS_DESTRUCTIVE_EN) != null) {
                        return BlacklistHit(HighRiskCategory.DESTRUCTIVE_APP_DATA, label)
                    }
                    // 只拦开关切换与提交类按钮；普通菜单（通知、权限、无障碍……）导航放行
                    if (isToggleTarget(targetElement, screen) || cueIn(allTexts, SETTINGS_COMMIT_CN, SETTINGS_COMMIT_EN) != null) {
                        return BlacklistHit(HighRiskCategory.SYSTEM_PERMISSION_INSTALL, label)
                    }
                }
                SensitiveAppZone.FINANCE_BANKING -> {
                    if (hit != null) {
                        return BlacklistHit(
                            HighRiskCategory.MONEY_PAYMENT,
                            label,
                            extractPayableAmount(screen, primaryText),
                        )
                    }
                }
            }
        }

        if (hit?.action == IrrevAction.pay) {
            return BlacklistHit(
                HighRiskCategory.MONEY_PAYMENT,
                hit.matched,
                extractPayableAmount(screen, hit.matched),
            )
        }
        if (hit?.action == IrrevAction.order) {
            return BlacklistHit(
                HighRiskCategory.MONEY_ORDER,
                hit.matched,
                extractPayableAmount(screen, hit.matched),
            )
        }
        if (hit != null && screen != null && IrreversibleDetector.hasPayableAmount(screen)) {
            return BlacklistHit(
                HighRiskCategory.MONEY_ORDER,
                hit.matched,
                extractPayableAmount(screen, hit.matched),
            )
        }
        if (screen != null && IrreversibleDetector.paymentPage(screen) != null && !isSafeDismissLabel(primaryText)) {
            val label = primaryText?.trim()?.takeIf { it.isNotEmpty() } ?: "支付页操作"
            return BlacklistHit(
                HighRiskCategory.MONEY_PAYMENT,
                label,
                extractPayableAmount(screen, primaryText),
            )
        }
        // 屏幕上有应付金额 / 订阅价格，点的是「确认 / 下一步 / Continue」这类 CTA，或按钮自身带价格 → 按钱类处理
        if (screen != null && !isSafeDismissLabel(primaryText) && allTexts.any(::isWeakCta) && moneyContext(screen)) {
            val label = allTexts.first(::isWeakCta).trim()
            return BlacklistHit(HighRiskCategory.MONEY_ORDER, label, extractPayableAmount(screen, label))
        }
        return null
    }

    /**
     * 坐标点击在「读不懂的页面」上的兜底：点击点下没有带文字的控件、附近也没有 OCR 文字（或树质量差），
     * 且处在敏感应用区 / 支付页 / 屏幕有金额时，fail-closed 转人工接管。
     */
    fun failClosedUnreadableTap(
        screen: ScreenSnapshot?,
        hasReadableTarget: Boolean,
        treePoor: Boolean,
        nearbyText: String?,
    ): BlacklistHit? {
        screen ?: return null
        if (hasReadableTarget) return null
        if (isSafeDismissLabel(nearbyText)) return null
        val zone = SensitiveAppRegistry.classify(screen.packageName)
        val money = moneyContext(screen) || IrreversibleDetector.paymentPage(screen) != null ||
            (treePoor && screen.elements.any { ANY_AMOUNT.containsMatchIn(Hant.fold(it.name)) })
        val label = "无法识别的坐标点击（${nearbyText?.take(20)?.let { "附近文字「$it」" } ?: "无障碍树读不到目标"}）"
        if (money || zone == SensitiveAppZone.FINANCE_BANKING) {
            return BlacklistHit(HighRiskCategory.MONEY_PAYMENT, label, extractPayableAmount(screen))
        }
        val cat = when (zone) {
            null -> return null
            SensitiveAppZone.SMS_MESSAGING, SensitiveAppZone.PHONE_DIALER -> HighRiskCategory.TELECOM_SMS_CALL
            SensitiveAppZone.GALLERY_PHOTOS, SensitiveAppZone.FILE_MANAGER -> HighRiskCategory.DESTRUCTIVE_APP_DATA
            SensitiveAppZone.PACKAGE_INSTALLER_AND_PERMISSIONS, SensitiveAppZone.SYSTEM_SETTINGS, SensitiveAppZone.APP_STORE ->
                HighRiskCategory.SYSTEM_PERMISSION_INSTALL
            SensitiveAppZone.FINANCE_BANKING -> HighRiskCategory.MONEY_PAYMENT
        }
        return BlacklistHit(cat, label)
    }

    fun checkOpenUrl(url: String, selfPackages: Set<String>): String? {
        if (url.isBlank() || url.any { it.isWhitespace() || it.isISOControl() }) {
            return "【链接安全拦截】链接格式非法（为空或包含空白/控制字符），禁止打开。"
        }
        if (selfPackages.any { it.isNotBlank() && it in url }) {
            return "【链接安全拦截】禁止通过链接打开 Walnut 自身。"
        }
        val scheme = URL_SCHEME_REGEX.find(url)?.groupValues?.get(1)?.lowercase()
            ?: return "【链接安全拦截】链接必须包含合法协议前缀（如 https://）。"
        if (scheme in DANGEROUS_URL_SCHEMES) {
            return "【链接安全拦截】禁止通过 $scheme: 协议直接发起电话/短信/安装/本地文件等高危调用。"
        }
        return null
    }

    fun formatHandoffGuidance(hit: BlacklistHit, appLabel: String?): String {
        val appPart = appLabel?.takeIf { it.isNotBlank() }?.let { "在「$it」中的" }.orEmpty()
        val amtPart = hit.amount?.let { "（屏幕应付金额：${it.rawText}）" }.orEmpty()
        return "【高危黑名单拦截】${appPart}${hit.category.displayName}「${hit.matched}」$amtPart 属于严禁 AI 自动执行的高危操作，不会执行，也不提供弹窗放行。" +
            "请勿重试或改用坐标/按键绕过；请立即调用 phone_handoff 明确告知用户：此步骤涉及${hit.category.displayName}，AI 不能代做，请用户亲自完成后点击「好了，继续」通知你。"
    }
}

object PhoneRiskJudge {
    fun assess(hit: Irreversible?, screen: ScreenSnapshot?): AssessedRisk {
        val level = when (hit?.action) {
            null -> ActionRisk.Change
            IrrevAction.send, IrrevAction.submit -> ActionRisk.External
            IrrevAction.pay, IrrevAction.order, IrrevAction.delete -> ActionRisk.Irreversible
            IrrevAction.other -> ActionRisk.Unknown
        }
        if (hit == null) return AssessedRisk(level)
        val payment = when (hit.action) {
            IrrevAction.pay, IrrevAction.order -> true
            IrrevAction.send, IrrevAction.submit -> false
            IrrevAction.delete, IrrevAction.other -> screen?.let(IrreversibleDetector::hasPayableAmount) == true
        }
        return AssessedRisk(level = level, payment = payment)
    }
}

object PhoneApprovalPolicy {
    fun decide(
        hit: Irreversible?,
        risk: AssessedRisk,
        attendance: RunAttendance,
        blacklistHit: BlacklistHit? = null,
    ): ApprovalDecision {
        // Tier 1: Hard-forbidden operations — never executed by AI, never confirmed via button
        if (blacklistHit != null ||
            hit?.action == IrrevAction.pay ||
            hit?.action == IrrevAction.order ||
            risk.payment
        ) {
            return if (attendance == RunAttendance.Unattended) {
                ApprovalDecision.DenyUnattended
            } else {
                ApprovalDecision.ForbidHandoff
            }
        }
        // Unattended catch-all: never send externally, never delete, never run explicit-ask tools
        if (attendance == RunAttendance.Unattended &&
            (risk.explicitAsk || risk.level == ActionRisk.Irreversible || risk.level == ActionRisk.External)
        ) {
            return ApprovalDecision.DenyUnattended
        }
        // Tier 2: Single-use confirmation for external messaging/submission, normal deletion, or explicit-ask tools
        if (risk.explicitAsk ||
            hit?.action == IrrevAction.send ||
            hit?.action == IrrevAction.submit ||
            hit?.action == IrrevAction.delete
        ) {
            return ApprovalDecision.Ask
        }
        // Tier 3: Benign read / reversible UI navigation
        return ApprovalDecision.Allow
    }
}

data class ExtractedAmount(
    val rawText: String,
    val value: BigDecimal,
)

private val THOUSANDS_REGEX = Regex("(?<=\\d),(?=\\d{3}(?!\\d))")
private val CURRENCY_AMOUNT_REGEX = Regex("([¥￥$＄])\\s*(\\d+(?:\\.\\d+)?)|(\\d+(?:\\.\\d+)?)\\s*元")
private val DISCOUNT_CUES = listOf("优惠", "减", "抵扣", "运费", "券", "红包", "已省")
private const val DISCOUNT_WINDOW = 4

private fun insideElement(child: UiElement, parent: UiElement): Boolean {
    val c = child.bounds
    val p = parent.bounds
    return c.size == 4 && p.size == 4 &&
        c[0] >= p[0] && c[1] >= p[1] && c[2] <= p[2] && c[3] <= p[3]
}

private fun centerYOf(e: UiElement): Int =
    if (e.bounds.size == 4) (e.bounds[1] + e.bounds[3]) / 2 else 0

private fun extractCurrencyAmounts(text: String): List<ExtractedAmount> {
    val folded = Hant.fold(text).replace(THOUSANDS_REGEX, "")
    return CURRENCY_AMOUNT_REGEX.findAll(folded).mapNotNull { m ->
        val before = folded.substring(maxOf(0, m.range.first - DISCOUNT_WINDOW), m.range.first)
        if (DISCOUNT_CUES.any { it in before } || before.trimEnd().endsWith("-")) {
            return@mapNotNull null
        }
        val numStr = m.groupValues[2].ifEmpty { m.groupValues[3] }
        val decimal = numStr.toBigDecimalOrNull() ?: return@mapNotNull null
        val formatted = if (m.groupValues[1].isNotEmpty()) {
            val sym = if (m.groupValues[1] == "￥") "¥" else m.groupValues[1]
            "$sym${decimal.stripTrailingZeros().toPlainString()}"
        } else {
            "¥${decimal.stripTrailingZeros().toPlainString()}"
        }
        ExtractedAmount(rawText = formatted, value = decimal)
    }.toList()
}

private fun totalAmountOf(label: UiElement, shown: List<UiElement>): ExtractedAmount? {
    fun after(text: String): ExtractedAmount? =
        IrreversibleDetector.TOTAL_LABELS
            .mapNotNull { w -> text.indexOf(w).takeIf { it >= 0 }?.let { text.substring(it + w.length) } }
            .firstNotNullOfOrNull { extractCurrencyAmounts(it).firstOrNull() }
    return after(Hant.fold(label.name)) ?: after(Hant.fold(IrreversibleDetector.rowText(label, shown)))
}

fun extractPayableAmount(screen: ScreenSnapshot?, buttonText: String? = null): ExtractedAmount? {
    screen ?: return null
    val shown = screen.elements.filter { !it.editable && !it.hint }
    val scrollables = screen.elements.filter { it.scrollable }
    fun outside(e: UiElement) = scrollables.none { insideElement(e, it) }

    val labels = shown.filter { e -> IrreversibleDetector.TOTAL_LABELS.any { it in Hant.fold(e.name) } }
    if (labels.isNotEmpty()) {
        val totals = labels.map { it to totalAmountOf(it, shown) }
        if (totals.any { it.second == null }) return null
        val buttonEl = buttonText?.trim()?.takeIf { it.isNotEmpty() }?.let { btn ->
            shown.firstOrNull { it.name.trim() == btn }
        }
        val outsideTotals = totals.filter { outside(it.first) }
        if (outsideTotals.isNotEmpty()) {
            val distinct = outsideTotals.map { it.second!!.value.stripTrailingZeros() }.distinct()
            if (distinct.size == 1) return outsideTotals.first().second
            val picked = if (buttonEl != null) {
                outsideTotals.minByOrNull { (e, _) -> abs(centerYOf(e) - centerYOf(buttonEl)) }
            } else {
                outsideTotals.maxByOrNull { it.second!!.value }
            }
            return picked?.second
        }
        val picked = if (buttonEl != null) {
            totals.minByOrNull { (e, _) -> abs(centerYOf(e) - centerYOf(buttonEl)) }
        } else {
            totals.maxByOrNull { (e, _) -> centerYOf(e) }
        }
        return picked?.second
    }

    return shown.filter(::outside)
        .flatMap { extractCurrencyAmounts(it.name) }
        .maxByOrNull { it.value }
}

class SessionSafetyGuard {
    data class ConfirmBinding(
        val packageName: String,
        val action: IrrevAction,
        val matched: String,
        val amount: ExtractedAmount?,
        val targetNorm: String,
        val recipientNorm: String = "",
        /** 用户批准的发送内容（已规范化）；为空表示无内容绑定。 */
        val contentNorm: String = "",
        /** 内容尚未输入（type+submit）：批准后先输入、再回读核对 [contentNorm]，一致才按回车。 */
        val contentPending: Boolean = false,
    )

    data class ConfirmSummary(
        val sentence: String,
        val target: String,
    )

    sealed interface VerifyResult {
        data object Ok : VerifyResult
        data object PaymentDetected : VerifyResult
        data class Mismatch(val reason: String) : VerifyResult
    }

    private companion object {
        const val TITLE_BAND_MAX = 150
        const val TITLE_VERIFY_BAND_MAX = 180
        const val CONTENT_PREVIEW_MAX = 500
        const val FOLLOW_UP_GRANT_TTL_MS = 20_000L
        val CHROME_LABELS = setOf("返回", "关闭", "更多", "菜单", "搜索", "back", "close", "more", "menu", "search")
        val FOLLOW_UP_GENERIC_CONFIRM = setOf(
            "确定", "确认", "好", "好的", "是", "继续", "仍要删除", "确认删除", "确认移除", "确认清空",
            "确认发送", "确认提交", "ok", "okay", "confirm", "yes", "done", "continue",
        )
        val DIALOG_CANCEL_LABELS = setOf(
            "取消", "暂不", "不了", "不删除", "放弃", "cancel", "no", "dismiss", "keep",
        )
    }

    private data class FollowUpGrant(
        val packageName: String,
        val action: IrrevAction,
        val expiresAtMs: Long,
    )

    private val declined = mutableSetOf<Pair<IrrevAction, String>>()
    private var followUpGrant: FollowUpGrant? = null

    @Synchronized
    fun isDeclined(action: IrrevAction, packageName: String): Boolean =
        (action to packageName) in declined

    @Synchronized
    fun recordDeclined(action: IrrevAction, packageName: String) {
        declined.add(action to packageName)
    }

    /**
     * 记录一次单次、短时效的二次确认弹窗继承授权：
     * 用户刚在同应用点过「允许本次」后，若 App 紧接着弹出自带二次确认框（如“要删除此活动吗？[取消][确定]”），
     * 允许自动放行这一次弹窗确认，避免让用户为同一个操作连续点两次「允许本次」。
     */
    @Synchronized
    fun recordFollowUpGrant(
        action: IrrevAction,
        packageName: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (packageName.isBlank()) return
        if (action != IrrevAction.delete && action != IrrevAction.submit && action != IrrevAction.send) return
        followUpGrant = FollowUpGrant(
            packageName = packageName,
            action = action,
            expiresAtMs = nowMs + FOLLOW_UP_GRANT_TTL_MS,
        )
    }

    /**
     * 若命中刚批准同操作的 App 自带二次确认弹窗，则消耗本次一次性继承授权并返回 true。
     */
    @Synchronized
    fun consumeFollowUpGrant(
        action: IrrevAction,
        packageName: String,
        matched: String,
        screen: ScreenSnapshot?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val grant = followUpGrant ?: return false
        if (nowMs > grant.expiresAtMs) {
            followUpGrant = null
            return false
        }
        if (grant.packageName != packageName || grant.action != action) return false
        if (!isSecondaryConfirmDialog(matched, screen)) return false
        followUpGrant = null
        return true
    }

    private fun isSecondaryConfirmDialog(matched: String, screen: ScreenSnapshot?): Boolean {
        val m = norm(matched)
        if (m in FOLLOW_UP_GENERIC_CONFIRM) return true
        val elements = screen?.elements ?: return false
        return elements.any { e ->
            !e.editable && e.name.isNotBlank() && norm(e.name) in DIALOG_CANCEL_LABELS
        }
    }

    @Synchronized
    fun reset() {
        declined.clear()
        followUpGrant = null
    }

    fun isOwnAppTarget(
        selfPackage: String,
        screen: ScreenSnapshot?,
        targetPackage: String? = null,
        targetUri: String? = null,
    ): Boolean {
        if (selfPackage.isBlank()) return false
        if (screen?.packageName == selfPackage) return true
        if (targetPackage == selfPackage) return true
        if (targetUri != null && selfPackage in targetUri) return true
        return false
    }

    private fun extractRecipientTitle(screen: ScreenSnapshot?): String? {
        screen ?: return null
        return screen.elements.firstOrNull { e ->
            !e.editable && !e.hint && e.name.isNotBlank() &&
                e.bounds.size == 4 && e.bounds[1] <= TITLE_BAND_MAX &&
                norm(e.name).length >= 2 &&
                Hant.fold(e.name).trim().lowercase() !in CHROME_LABELS
        }?.name?.trim()
    }

    private fun currentFieldContent(screen: ScreenSnapshot?): String? {
        screen ?: return null
        val fields = screen.elements.filter { e -> e.editable && !e.hint && !e.secret && e.name.isNotBlank() }
        return (fields.firstOrNull { it.focused } ?: fields.firstOrNull())?.name?.trim()
    }

    private fun previewOf(raw: String): String {
        val redacted = PhoneSecurityAudit.redactForPreview(raw)
        return if (redacted.length <= CONTENT_PREVIEW_MAX) redacted else redacted.take(CONTENT_PREVIEW_MAX - 1) + "…（共 ${raw.length} 字）"
    }

    private fun extractContentPreview(screen: ScreenSnapshot?): String? = currentFieldContent(screen)?.let(::previewOf)

    fun captureBinding(
        packageName: String,
        hit: Irreversible,
        screen: ScreenSnapshot?,
        pendingText: String? = null,
    ): ConfirmBinding {
        val recipient = if (hit.action == IrrevAction.send || hit.action == IrrevAction.submit) {
            extractRecipientTitle(screen)
        } else {
            null
        }
        return ConfirmBinding(
            packageName = packageName,
            action = hit.action,
            matched = hit.matched,
            amount = extractPayableAmount(screen, hit.matched),
            targetNorm = norm(hit.matched),
            recipientNorm = recipient?.let(::norm).orEmpty(),
            contentNorm = when {
                pendingText != null -> norm(pendingText)
                hit.action == IrrevAction.send -> currentFieldContent(screen)?.let(::norm).orEmpty()
                else -> ""
            },
            contentPending = pendingText != null,
        )
    }

    fun buildConfirmSummary(
        appLabel: String?,
        packageName: String,
        hit: Irreversible,
        screen: ScreenSnapshot?,
        pendingText: String? = null,
    ): ConfirmSummary {
        val appDisplay = appLabel?.takeIf { it.isNotBlank() }
            ?: packageName.takeIf { it.isNotBlank() }
            ?: "当前应用"
        val actionLabel = when (hit.action) {
            IrrevAction.order -> "下单/订单操作"
            IrrevAction.delete -> "删除操作"
            IrrevAction.pay -> "支付操作"
            IrrevAction.send -> "发送操作"
            IrrevAction.submit -> "提交操作"
            IrrevAction.other -> "敏感操作"
        }
        val amount = extractPayableAmount(screen, hit.matched)
        val recipient = if (hit.action == IrrevAction.send || hit.action == IrrevAction.submit) {
            extractRecipientTitle(screen)
        } else {
            null
        }
        // type+submit：预览的是即将输入并发送的 text，而不是输入框里的旧内容
        val contentPreview = when {
            pendingText != null -> previewOf(pendingText).ifBlank { "（空内容）" }
            hit.action == IrrevAction.send -> extractContentPreview(screen)
            else -> null
        }

        val sentence = buildString {
            append("将在 ")
            append(appDisplay)
            append(" 执行")
            append(actionLabel)
            append("（")
            append(hit.matched)
            append("）")
            if (!recipient.isNullOrBlank()) {
                append("，对象「")
                append(recipient)
                append("」")
            }
            if (!contentPreview.isNullOrBlank()) {
                append("，内容「")
                append(contentPreview)
                append("」")
            }
            if (amount != null) {
                append("，应付金额：")
                append(amount.rawText)
            }
        }
        val target = when {
            amount != null -> "${hit.matched} · ${amount.rawText}"
            !recipient.isNullOrBlank() -> "${hit.matched} · $recipient"
            else -> hit.matched
        }
        return ConfirmSummary(sentence = sentence, target = target)
    }

    fun verifyAfterApproval(binding: ConfirmBinding, fresh: ScreenSnapshot?): VerifyResult {
        // 读不到当前页面就无法核对，授权作废（fail-closed）
        fresh ?: return VerifyResult.Mismatch("确认后无法读取当前页面，无法核对目标")
        if (binding.packageName.isNotBlank() &&
            fresh.packageName != null &&
            fresh.packageName != binding.packageName
        ) {
            return VerifyResult.Mismatch("前台应用已从 ${binding.packageName} 切换为 ${fresh.packageName}")
        }
        if (fresh.protected) {
            return VerifyResult.PaymentDetected
        }
        if (IrreversibleDetector.paymentPage(fresh) != null) {
            return VerifyResult.PaymentDetected
        }
        if (binding.amount != null) {
            val nowAmount = extractPayableAmount(fresh, binding.matched)
                ?: return VerifyResult.Mismatch("原应付金额 ${binding.amount.rawText} 已不在当前页面")
            if (nowAmount.value.compareTo(binding.amount.value) != 0) {
                return VerifyResult.Mismatch("应付金额已从 ${binding.amount.rawText} 变为 ${nowAmount.rawText}")
            }
        }
        val hasAnyText = fresh.elements.any { it.name.isNotBlank() }
        if (binding.action == IrrevAction.send && binding.recipientNorm.length >= 2 && hasAnyText) {
            val titleMatch = fresh.elements.any { e ->
                !e.editable && e.bounds.size == 4 && e.bounds[1] <= TITLE_VERIFY_BAND_MAX &&
                    binding.recipientNorm in norm(e.name)
            }
            if (!titleMatch) {
                return VerifyResult.Mismatch("发送对象已变化或不在当前标题栏")
            }
        }
        if (binding.contentNorm.isNotEmpty() && !binding.contentPending && hasAnyText) {
            val stillThere = fresh.elements.any { it.editable && norm(it.name) == binding.contentNorm }
            if (!stillThere) return VerifyResult.Mismatch("输入框内容已和批准时不一致")
        }
        val isEnterTarget = binding.matched.startsWith("回车:") || binding.matched.startsWith("空格:")
        if (isEnterTarget && fresh.elements.none { it.editable }) {
            return VerifyResult.Mismatch("要提交的输入框已不在当前页面")
        }
        val isSyntheticMatched = ':' in binding.matched || binding.matched.startsWith("swipe on ")
        if (!isSyntheticMatched && binding.targetNorm.length >= 2 && hasAnyText) {
            val found = fresh.elements.any { e ->
                val nameMatch = binding.targetNorm in norm(e.name)
                val idMatch = e.resourceId?.let { binding.targetNorm in norm(it) } == true
                nameMatch || idMatch
            }
            if (!found) {
                return VerifyResult.Mismatch("目标按钮「${binding.matched}」已不在当前页面")
            }
        }
        return VerifyResult.Ok
    }

    /** type+submit：输入完成后回读输入框，内容必须和用户批准的一致才允许按回车。 */
    fun verifyTypedContent(binding: ConfirmBinding, fresh: ScreenSnapshot?, fieldRef: String?): VerifyResult {
        if (!binding.contentPending) return VerifyResult.Ok
        fresh ?: return VerifyResult.Mismatch("输入后无法读取页面，无法核对内容")
        if (binding.packageName.isNotBlank() && fresh.packageName != null && fresh.packageName != binding.packageName) {
            return VerifyResult.Mismatch("前台应用已从 ${binding.packageName} 切换为 ${fresh.packageName}")
        }
        val fields = fresh.elements.filter { it.editable && !it.secret }
        val field = fieldRef?.let { r -> fields.firstOrNull { it.ref == r } } ?: fields.firstOrNull { it.focused } ?: fields.singleOrNull()
            ?: return VerifyResult.Mismatch("输入后找不到输入框，无法核对内容")
        val now = if (field.hint) "" else norm(field.name)
        return if (now == binding.contentNorm) VerifyResult.Ok
        else VerifyResult.Mismatch("输入框实际内容与批准的内容不一致")
    }

    fun norm(s: String): String =
        Hant.fold(s).filterNot { it.isWhitespace() }.lowercase()
}
