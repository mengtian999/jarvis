package com.jarvis.app.update

import android.app.Activity

/**
 * full（官网）渠道的 [PlayUpdateManager] 占位实现。
 *
 * 官网包没有 PlayCore 依赖，也不该有——它走 [UpdateChecker] 的三源
 * APK 自更新。这个文件存在的唯一原因：共享代码（AboutScreen /
 * CheckUpdateSection）要在两个 flavor 下编译通过，调用点按
 * [com.jarvis.app.Capabilities.storeBuild] 分流。
 *
 * 返回 [PlayUpdateStatus.Unavailable] 而不是抛异常：万一哪天分流逻辑写错
 * 让官网包走到这里，用户看到的是"Play 不可用"，不是崩溃。
 */
object PlayUpdateManager {

    const val REQUEST_CODE = 0x504C

    @Suppress("UNUSED_PARAMETER")
    suspend fun checkAndUpdate(activity: Activity): PlayUpdateStatus = PlayUpdateStatus.Unavailable
}
