package io.github.hypercar.carui

import android.os.IBinder
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeDisplay
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.delay

/**
 * Samsung DeX 车机输出。
 *
 * 车机是 CarPlay 的接收端（sink），HyperCar 是发送端（source），视频只有一路编码器 Surface。
 * 所以「把 DeX 投上车机」= 让 HyperCar 自建的那块虚拟屏里跑三星 DeX 桌面。
 *
 * 0.1.0.740 的实测结果：只写 force_desktop_mode_on_external_displays 一个开关不够，
 * 描述符里起来的不是 DeX Home（probe hit=false）。桌面模式需要 3 个全局开关一起，
 * 而且不能靠 HOME 意图去猜，得先问系统 DeX Home 的真实 Activity 再点名启动。
 */
internal object DexDesktop {
    private const val KEY_FORCE = "force_desktop_mode_on_external_displays"
    private const val KEY_FREEFORM = "enable_freeform_support"
    private const val KEY_MULTI_WINDOW = "enable_non_resizable_multi_window"
    /** 旧版 One UI（API 28–35）的 DeX 桌面；One UI 8 / Android 16 上已经没有这个包。 */
    private const val DEX_HOME_LEGACY = "com.sec.android.app.desktoplauncher"
    /** One UI 8 / Android 16：DeX 桌面并进 One UI 桌面，入口是 SECONDARY_HOME。 */
    private const val DEX_HOME_CURRENT =
        "com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher"
    /** 真起来的判据：系统给这块屏加了 Dex 任务栏窗口。 */
    private const val DEX_PROBE_WINDOW = "DexTaskbarWindow"

    /** DeX 真的起来了吗：只有它 true 时，首页自动恢复才会让位给 DeX，避免把 DeX 顶掉。 */
    @Volatile
    var active: Boolean = false
        private set

    fun enabled(): Boolean = SettingsStore.dexDesktop

    /** 建屏之前调用：on=true 打开桌面模式，on=false 还原系统默认。 */
    suspend fun prepare(owner: IBinder?, on: Boolean) {
        val canRun = { owner == null || SpikeShell.userServiceBinder === owner }
        val value = if (on) 1 else 0
        if (!on) active = false
        for (key in listOf(KEY_FORCE, KEY_FREEFORM, KEY_MULTI_WINDOW)) {
            val r = ShizukuTools.exec("settings put global $key $value", 4_000, canRun)
            HyperCarRepo.log("DEX: set $key=$value ok=${r.ok} err=${r.err.take(80)}")
        }
    }

    /**
     * 在指定副屏上拉起 DeX 桌面。
     * 成功返回一段可写进日志的说明；失败返回 null，调用方回退自绘车机首页（不会把车机搞黑）。
     */
    suspend fun launchHome(displayId: Int, owner: IBinder?, current: () -> Boolean): String? {
        if (displayId <= 0) return null
        val canRun = { current() && (owner == null || SpikeShell.userServiceBinder === owner) }
        diagnose(canRun, displayId)

        // 1) 点名启动：先问系统这块屏该用哪个桌面，再逐个候选点名启动。
        val resolved = resolveDexHome(canRun)
        for (component in listOfNotNull(resolved, DEX_HOME_CURRENT, DEX_HOME_LEGACY).distinct()) {
            val cmd = "am start -n $component --display $displayId"
            val r = ShizukuTools.exec(cmd, 8_000, canRun)
            HyperCarRepo.log("DEX: 显式启动 $component exit=${r.code} out=${oneLine(r.out, 60)} err=${oneLine(r.err, 80)}")
            if (probe(canRun, "explicit")) return markActive(displayId)
            if (!canRun()) return null
        }

        // 2) 再试通用 HOME 意图（系统按这块屏的桌面模式选择桌面）。
        val home = "am start -a android.intent.action.MAIN -c android.intent.category.HOME --display $displayId"
        val started = SpikeDisplay.launchWithRetry(home, canRun, retry = true) {
            ShizukuTools.exec(home, 8_000, canRun)
        }
        if (!started.ok) HyperCarRepo.log("DEX: HOME 启动失败 ${started.detail}")
        if (probe(canRun, "home")) return markActive(displayId)

        active = false
        HyperCarRepo.log("DEX: 未检测到 DeX 桌面，回退自绘车机首页")
        return null
    }

    private fun markActive(displayId: Int): String {
        active = true
        return "DexHome display=$displayId"
    }

    /** 探测：这块屏上出现 Dex 任务栏窗口，或活动栈里是 DeX 桌面，就算成功。 */
    private suspend fun probe(canRun: () -> Boolean, tag: String): Boolean {
        delay(1_500)
        if (!canRun()) return false
        val wins = ShizukuTools.exec("dumpsys window windows | grep -c $DEX_PROBE_WINDOW", 6_000, canRun)
        val bars = wins.out.trim().toIntOrNull() ?: 0
        HyperCarRepo.log("DEX: probe[$tag] taskbar=$bars")
        if (bars > 0) return true
        val acts = ShizukuTools.exec(
            "dumpsys activity activities | grep -i -m2 'honeyspace.dexservice.SecondaryLauncher'",
            6_000, canRun,
        )
        HyperCarRepo.log("DEX: probe[$tag] activity hit=${acts.out.contains("SecondaryLauncher")} ${oneLine(acts.out, 120)}")
        return acts.out.contains("SecondaryLauncher")
    }
    /** 问系统：这类屏该用哪个桌面（One UI 8 走 SECONDARY_HOME，旧版走 desktoplauncher）。 */
    private suspend fun resolveDexHome(canRun: () -> Boolean): String? {
        val r = ShizukuTools.exec(
            "cmd package query-activities -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME",
            6_000, canRun,
        )
        val hit = r.out.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("com.sec.android.app.launcher/") }
        HyperCarRepo.log("DEX: resolve exit=${r.code} hit=$hit err=${oneLine(r.err, 80)}")
        return hit
    }

    /** 一次性把判断依据打进日志：装没装、三个开关的值、这块屏的系统描述。 */
    private suspend fun diagnose(canRun: () -> Boolean, displayId: Int) {
        val pkg = ShizukuTools.exec("pm list packages | grep -i -E 'desktop|dexhome|dex\\.desktop'", 8_000, canRun)
        HyperCarRepo.log("DEX-DIAG: pkg ${oneLine(pkg.out, 300)}")
        val set = ShizukuTools.exec(
            "settings get global $KEY_FORCE; settings get global $KEY_FREEFORM; settings get global $KEY_MULTI_WINDOW",
            6_000, canRun,
        )
        HyperCarRepo.log("DEX-DIAG: settings ${oneLine(set.out, 80)}")
        val flags = ShizukuTools.exec("dumpsys display | grep -i -m1 'mDisplayId=$displayId'", 8_000, canRun)
        HyperCarRepo.log("DEX-DIAG: display ${oneLine(flags.out, 300)}")
    }

    private fun oneLine(text: String, limit: Int): String =
        text.replace('\n', ' ').replace('\r', ' ').trim().take(limit)
}
