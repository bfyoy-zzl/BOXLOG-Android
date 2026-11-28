package com.boxlog.app.update

import java.io.File

/**
 * 更新模块对外暴露的全部界面状态。
 *
 * 放在 update 包里而不是 ViewModel 里，是为了让「状态 -> 文案」这部分纯逻辑可以单测，
 * 也避免 update 反向依赖 ui。
 */
data class UpdateUiState(
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val progress: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    /** 检查到的新版本；非 null 表示有待处理的新版本 */
    val available: UpdateInfo? = null,
    /** 已下载且校验通过的安装包 */
    val readyApk: File? = null,
    val autoCheck: Boolean = true,
    val lastCheckAt: Long = 0L,
    /** 面向用户的短提示（已最新 / 无版本 / 检查失败…） */
    val message: String? = null,
    /** 下载或安装失败的原因，弹窗里展示并给「重试」 */
    val error: String? = null,
    /** 已下载好，但系统还没允许本应用安装未知来源应用 */
    val needsInstallPermission: Boolean = false,
    /** 用户点过「稍后」：弹窗关掉，但 available 保留，设置页仍显示入口 */
    val dialogDismissed: Boolean = false
) {

    /** 是否应该自动弹出更新弹窗 */
    val dialogVisible: Boolean get() = available != null && !dialogDismissed

    /** `18.4 MB / 45.2 MB (41%)` */
    val progressText: String get() = UpdateFormat.progress(downloadedBytes, totalBytes, progress)

    /** 按钮应该显示什么，集中在这里，方便单测 */
    val primaryAction: UpdateAction
        get() = when {
            readyApk != null && needsInstallPermission -> UpdateAction.OpenPermission
            readyApk != null -> UpdateAction.Install
            downloading -> UpdateAction.CancelDownload
            error != null -> UpdateAction.Retry
            else -> UpdateAction.Download
        }
}

/** 弹窗主按钮的语义 */
enum class UpdateAction { Download, CancelDownload, Retry, Install, OpenPermission }
