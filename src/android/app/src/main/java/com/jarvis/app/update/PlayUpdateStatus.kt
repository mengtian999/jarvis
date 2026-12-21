package com.jarvis.app.update

/**
 * Play 版检查更新的结果。
 *
 * PlayCore 的类型不出这个边界：full flavor 的编译类路径里没有 PlayCore，
 * 共享代码（AboutScreen / CheckUpdateSection）只能看见这组纯 Kotlin 状态。
 * 两个 flavor 各有一份 PlayUpdateManager，返回同一组状态。
 */
sealed interface PlayUpdateStatus {

    /** 已是最新。 */
    data object UpToDate : PlayUpdateStatus

    /** 已拉起 Play 的更新流程，后续由系统接管（用户可能中途取消）。 */
    data object Started : PlayUpdateStatus

    /** 设备上没有可用的 Play 商店 / 更新服务（侧载、无 GMS 等）。 */
    data object Unavailable : PlayUpdateStatus

    /** 请求本身失败。message 直接给用户看，所以要是人话。 */
    data class Failed(val message: String) : PlayUpdateStatus
}
