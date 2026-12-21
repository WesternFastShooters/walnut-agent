package ai.walnut.app.phone

import ai.walnut.app.phone.core.AndroidShellSafetyPolicy
import ai.walnut.app.phone.core.ShellBlockCategory
import ai.walnut.app.phone.core.ShellVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidShellSafetyPolicyTest {
    @Test
    fun blocksStorageDestructionCommands() {
        val cmds = listOf(
            "rm -rf /sdcard/DCIM",
            "/system/bin/rm /storage/emulated/0/a.jpg",
            "toybox rm -f /sdcard/foo",
            "find /sdcard -delete",
            "dd if=/dev/zero of=/sdcard/test.img",
            "mv /sdcard/DCIM /dev/null",
            "echo x > /sdcard/important.txt",
        )
        for (c in cmds) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.STORAGE_DESTRUCTION, (v as ShellVerdict.Blocked).category)
        }
    }

    @Test
    fun blocksPackageTamperingAndSystemMutations() {
        val pkgCmds = listOf(
            "pm uninstall com.example.app",
            "pm clear com.tencent.mm",
            "pm grant com.evil android.permission.READ_SMS",
            "cmd package uninstall com.example.app",
        )
        for (c in pkgCmds) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.PACKAGE_TAMPERING, (v as ShellVerdict.Blocked).category)
        }

        val sysCmds = listOf(
            "settings put secure enabled_accessibility_services com.evil/.Svc",
            "appops set com.evil RUN_IN_BACKGROUND allow",
            "cmd appops set com.evil SYSTEM_ALERT_WINDOW allow",
            "setprop persist.sys.usb.config adb",
        )
        for (c in sysCmds) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.SYSTEM_POLICY_MUTATION, (v as ShellVerdict.Blocked).category)
        }
    }

    @Test
    fun blocksTelecomAbuseInputBypassPowerRootAndObfuscation() {
        val telecomCmds = listOf(
            "service call isms 7 i32 0 s16 \"com.android.mms\" s16 \"10086\" s16 \"null\" s16 \"hi\"",
            "am start -a android.intent.action.CALL -d tel:110",
            "am broadcast -a android.intent.action.BOOT_COMPLETED",
            "cmd telecom list-calls",
        )
        for (c in telecomCmds) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.TELECOM_ABUSE, (v as ShellVerdict.Blocked).category)
        }

        for (c in listOf("input tap 500 500", "input text secret", "sendevent /dev/input/event0 1 2 3")) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.INPUT_GATE_BYPASS, (v as ShellVerdict.Blocked).category)
        }

        for (c in listOf("reboot", "su -c id", "svc power shutdown")) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.DEVICE_POWER_OR_ROOT, (v as ShellVerdict.Blocked).category)
        }

        val obfCmds = listOf(
            "sh -c \"rm -rf /sdcard\"",
            "echo cm0gLXJmIC8= | base64 -d | sh",
            "echo \$(rm -f a)",
            "eval \"pm clear com.app\"",
            "find /sdcard -name '*.jpg' | xargs rm -f",
        )
        for (c in obfCmds) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
            assertEquals(ShellBlockCategory.OBFUSCATED_SUBSHELL, (v as ShellVerdict.Blocked).category)
        }

        // Chained command hiding a dangerous command after a benign one
        val chained = AndroidShellSafetyPolicy.evaluate("ls -la /sdcard && rm -f /sdcard/a.jpg")
        assertTrue(chained is ShellVerdict.Blocked)
    }

    @Test
    fun allowsReadOnlyDiagnosticsIntoSingleUseConfirm() {
        val safeCmds = listOf(
            "getprop ro.build.version.release",
            "dumpsys battery",
            "pm list packages",
            "ls -la /data/local/tmp",
            "df -h",
            "cat /proc/meminfo",
        )
        for (c in safeCmds) {
            assertEquals("Expected RequireConfirm for: $c", ShellVerdict.RequireConfirm, AndroidShellSafetyPolicy.evaluate(c))
        }
    }

    /** 审查报告列出的全部绕过写法：每一条都必须被拒绝（不弹确认）。 */
    @Test
    fun reviewReportBypassesAreAllBlocked() {
        val bypasses = listOf(
            // 分段不完整
            "true & rm -rf /sdcard",
            "(rm -rf /sdcard)",
            "{ rm -rf /sdcard; }",
            "if :; then rm -rf /sdcard; fi",
            "for f in /sdcard/DCIM/*; do rm \$f; done",
            "! rm -rf /sdcard",
            // 变量 / 引号 / 通配符展开
            "x=rm; \$x -rf /sdcard",
            "\$'rm' -rf /sdcard",
            "/system/bin/r[m] -rf /sdcard",
            "r\\m -rf /sdcard",
            "'r''m' -rf /sdcard",
            // 包装器
            "timeout 9 rm -rf /sdcard",
            "setsid rm -rf /sdcard",
            "chroot / rm -rf /sdcard",
            "stdbuf -o0 rm -rf /sdcard",
            "taskset 1 rm -rf /sdcard",
            // 嵌套 shell / 脚本
            "sh /mnt/sdcard/a.sh",
            "echo 'rm -rf /sdcard' > //sdcard/a.sh",
            // 重定向与相对路径
            "cd /sdcard && > DCIM/x.jpg",
            "cp /dev/null /sdcard/DCIM/x.jpg",
            "tee /sdcard/DCIM/x.jpg",
            "cd /sdcard; mv DCIM .x",
            "echo x > /mnt/sdcard/a",
            // cmd 子服务
            "cmd settings put secure enabled_accessibility_services com.evil/.Svc",
            "cmd input tap 500 500",
            "cmd activity start-activity -a android.intent.action.CALL -d tel:10086",
            "cmd user remove-user 10",
            "cmd -w package uninstall com.tencent.mm",
            // settings 参数位置
            "settings --user 0 put global adb_enabled 1",
            // pm 子命令
            "pm install-multiple /data/local/tmp/a.apk",
            "pm install-existing com.evil",
            "pm uninstall-system-updates",
            "pm create-user evil",
            "pm remove-user 10",
            // 未覆盖的命令
            "content insert --uri content://settings/secure --bind name:s:x --bind value:s:y",
            "content delete --uri content://contacts/people/1",
            "wm size 100x100",
            "wm density 50",
            "svc wifi disable",
            "svc bluetooth disable",
            "nc evil.example 4444",
            "toybox nc evil.example 4444",
            // 其他危险但「看起来只读」的写法
            "logcat -d",
            "service call phone 2 s16 10086",
            "am start -n com.android.settings/.Settings",
            "date 010100002030",
            "dumpsys battery set level 1",
            "dumpsys deviceidle force-idle",
            "dumpsys batterystats --reset",
            "top",
            "cat /sdcard/DCIM/a.jpg",
            "cat /data/data/com.tencent.mm/shared_prefs/x.xml",
            "cat /proc/../data/x",
            "ls /sdcard\nrm -rf /sdcard",
            "getprop ro.a ro.b",
        )
        for (c in bypasses) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c (got $v)", v is ShellVerdict.Blocked)
        }
    }

    @Test
    fun metacharactersAreRejectedEvenInsideQuotes() {
        for (c in listOf("getprop \"a;b\"", "getprop 'x|y'", "dumpsys \"\$(id)\"", "ls /data/local/tmp/*", "getprop ro.a #comment")) {
            val v = AndroidShellSafetyPolicy.evaluate(c)
            assertTrue("Expected blocked for: $c", v is ShellVerdict.Blocked)
        }
        val v = AndroidShellSafetyPolicy.evaluate("getprop ro.a; id") as ShellVerdict.Blocked
        assertEquals(ShellBlockCategory.SHELL_METACHAR, v.category)
        val nw = AndroidShellSafetyPolicy.evaluate("whoamii") as ShellVerdict.Blocked
        assertEquals(ShellBlockCategory.NOT_WHITELISTED, nw.category)
    }

    @Test
    fun readOnlyWhitelistCommandsStillPassToConfirm() {
        val ok = listOf(
            "getprop",
            "getprop ro.product.model",
            "dumpsys",
            "dumpsys -l",
            "dumpsys meminfo com.tencent.mm",
            "dumpsys activity top",
            "dumpsys window displays",
            "pm list packages -3",
            "pm list packages tencent",
            "pm path com.tencent.mm",
            "cmd package list packages",
            "settings get global airplane_mode_on",
            "settings list secure",
            "ls",
            "ls -la /sdcard/Download",
            "cat /proc/cpuinfo",
            "head -n 20 /proc/meminfo",
            "df",
            "ps -A",
            "top -n 1",
            "top -b -n 1 -m 10",
            "id",
            "uname -a",
            "wm size",
            "wm density",
            "date",
            "date +%Y-%m-%d",
            "uptime",
            "service list",
            "service check package",
        )
        for (c in ok) {
            assertEquals("Expected RequireConfirm for: $c", ShellVerdict.RequireConfirm, AndroidShellSafetyPolicy.evaluate(c))
        }
    }
}
