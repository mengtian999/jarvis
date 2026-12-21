package com.jarvis.app.update

import android.app.Activity
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Play 渠道的更新入口——[com.google.android.play:app-update] 的 In-App Updates。
 *
 * Play 包不能自己下载安装 APK（`REQUEST_INSTALL_PACKAGES` 已在
 * `src/play/AndroidManifest.xml` 里摘掉），所以官网那套 [UpdateChecker]
 * 在这里整条链路都是关闭的。这个类补上 Play 自己的通道：由商店负责下载、
 * 校验、安装，政策明确允许。
 *
 * 走 IMMEDIATE：用户确认后全屏更新、装完自动重启。修 bug 的场景要的就是
 * 这个——不能让用户"下次冷启动再生效"，那和没更新没区别。FLEXIBLE 留给
 * 将来大版本。
 *
 * 结果不需要回传：IMMEDIATE 成功后进程会被替换，失败/取消由 Play 自己
 * 反馈。所以这里只报告"有没有拉起来"。
 */
object PlayUpdateManager {

    /** 交给 Play 的 requestCode。不参与 ActivityResultRegistry，只要求唯一。 */
    const val REQUEST_CODE = 0x504C

    suspend fun checkAndUpdate(activity: Activity): PlayUpdateStatus = withContext(Dispatchers.Main) {
        val manager = runCatching { AppUpdateManagerFactory.create(activity) }.getOrNull()
            ?: return@withContext PlayUpdateStatus.Unavailable

        val info = awaitInfo(manager).getOrElse {
            return@withContext PlayUpdateStatus.Failed(it.message ?: "Play update check failed")
        }

        when (info.updateAvailability()) {
            UpdateAvailability.UPDATE_AVAILABLE ->
                startImmediate(manager, info, activity)

            // 上次点了更新但没走完（进程被杀/用户切走）。Play 要求这时把
            // 流程接上去，否则这班更新会一直挂在那儿。
            UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
                startImmediate(manager, info, activity)

            else -> PlayUpdateStatus.UpToDate
        }
    }

    private fun startImmediate(
        manager: AppUpdateManager,
        info: AppUpdateInfo,
        activity: Activity,
    ): PlayUpdateStatus {
        if (!info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)) {
            return PlayUpdateStatus.Failed("Update type not allowed for this app")
        }
        return runCatching {
            manager.startUpdateFlowForResult(info, AppUpdateType.IMMEDIATE, activity, REQUEST_CODE)
            PlayUpdateStatus.Started
        }.getOrElse { err ->
            PlayUpdateStatus.Failed(err.message ?: "Play update flow failed")
        }
    }

    /**
     * Task 转挂起。不写 Task 类型——它的包名跟着 play-core 版本漂，
     * 链式调用让编译器自己推断，免得跟版本赛跑。
     */
    private suspend fun awaitInfo(manager: AppUpdateManager): Result<AppUpdateInfo> =
        suspendCancellableCoroutine { cont ->
            manager.appUpdateInfo
                .addOnSuccessListener { info ->
                    if (cont.isActive) cont.resume(Result.success(info))
                }
                .addOnFailureListener { err ->
                    if (cont.isActive) cont.resume(Result.failure(err))
                }
        }
}
