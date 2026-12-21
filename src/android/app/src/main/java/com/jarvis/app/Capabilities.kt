package com.jarvis.app

/**
 * [T-play-store] 渠道能力开关。
 *
 * [storeBuild] 来自 flavor：full = false（官网包，与加 flavor 之前完全一致），
 * play = true（Google Play 包，政策禁止的能力全部关掉）。
 *
 * 这里只做入口开关，不删代码：同一个 apk 源码两套壳，行为差异集中在这一个文件，
 * 方便以后政策松动时逐个放开。
 */
object Capabilities {

    /** Google Play 渠道包 */
    val storeBuild: Boolean = BuildConfig.PLAY_BUILD

    /** 无障碍服务（AI 操控其他 App）——Play 明令禁止用于自动化 */
    val accessibility: Boolean get() = !storeBuild

    /** 悬浮窗状态胶囊 */
    val overlay: Boolean get() = !storeBuild

    /** 全盘文件访问 / 外部文件夹挂载进沙箱 */
    val allFilesAccess: Boolean get() = !storeBuild

    /** 应用内检查更新 + 安装 APK */
    val selfUpdate: Boolean get() = !storeBuild

    /** Shizuku / AXManager 特权后端 */
    val shizuku: Boolean get() = !storeBuild

    /** 通知监听（读其他 App 的通知） */
    val notifyListener: Boolean get() = !storeBuild

    /** 联系人读写 */
    val contacts: Boolean get() = !storeBuild

    /** 日历读写 */
    val calendar: Boolean get() = !storeBuild

    /** 定位 */
    val location: Boolean get() = !storeBuild

    /** 精确闹钟（定时任务按时触发） */
    val exactAlarm: Boolean get() = !storeBuild

    /** 电池优化豁免 */
    val batteryExempt: Boolean get() = !storeBuild
}
