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
 * 所以「把 DeX 投上车机」不是再采集一次手机屏幕，而是把 HyperCar 自建的那块虚拟屏里
 * 跑的内容从「自绘车机首页」换成「三星 DeX 桌面」。
 *
 * 三星只在「新增一块外接屏」的那一刻读 force_desktop_mode_on_external_displays，
 * 因此 prepare() 必须在 SpikeShell.createDisplay() 之前调用。
 */
internal object DexDesktop {
    private const val KEY_FORCE_DESKTOP = "force_desktop_mode_on_external_displays"
    private const val DEX_HOME_PKG = "com.sec.android.app.desktoplauncher"

    /** DeX 真的起来了吗：只有它 true 时，首页自动恢复才会让位给 DeX，避免把 DeX 顶掉。 */
    @Volatile
    var active: Boolean = false
        private set

    fun enabled(): Boolean = SettingsStore.dexDesktop

    /** 建屏之前调用：on=true 打开「外接屏走桌面模式」，on=false 还原系统默认。 */
    suspend fun prepare(owner: IBinder?, on: Boolean) {
        val canRun = { owner == null || SpikeShell.userServiceBinder === owner }
        val value = if (on) 1 else 0
        if (!on) active = false
        val r = ShizukuTools.exec("settings put global $KEY_FORCE_DESKTOP $value", 4_000, canRun)
        HyperCarRepo.log("DEX: set $KEY_FORCE_DESKTOP=$value ok=${r.ok} err=${r.err.take(120)}")
    }

    /**
     * 在指定副屏上拉起 DeX 桌面。
     * 成功返回一段可写进日志的说明；失败返回 null，调用方回退到自绘车机首页（不会把车机搞黑）。
     */
    suspend fun launchHome(displayId: Int, owner: IBinder?, current: () -> Boolean): String? {
        if (displayId <= 0) return null
        val canRun = { current() && (owner == null || SpikeShell.userServiceBinder === owner) }
        // 不硬编码 Activity 名（三星各版本 DeX Home 类名不同），发 HOME 意图，由系统按
        // 「这块屏是外接桌面屏」来选择桌面；随后用包名探测确认起来的确实是 DeX。
        val cmd = "am start -a android.intent.action.MAIN -c android.intent.category.HOME --display $displayId"
        val started = SpikeDisplay.launchWithRetry(cmd, canRun, retry = true) {
            ShizukuTools.exec(cmd, 8_000, canRun)
        }
        if (!started.ok) {
            HyperCarRepo.log("DEX: HOME 启动失败 ${started.detail}")
            return null
        }
        delay(1_200)
        if (!canRun()) return null
        val probe = ShizukuTools.exec(
            "dumpsys activity activities | grep -i $DEX_HOME_PKG | head -3", 5_000, canRun,
        )
        val proof = probe.out.replace('\n', ' ').trim().take(200)
        HyperCarRepo.log("DEX: probe ok=${probe.ok} hit=${probe.out.contains(DEX_HOME_PKG)} $proof")
        if (!probe.out.contains(DEX_HOME_PKG)) {
            HyperCarRepo.log("DEX: 未检测到 DeX 桌面，回退自绘车机首页")
            active = false
            return null
        }
        active = true
        return "DexHome display=$displayId $proof"
    }
}
