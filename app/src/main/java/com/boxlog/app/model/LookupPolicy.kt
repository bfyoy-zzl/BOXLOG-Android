package com.boxlog.app.model

/**
 * 扫码反查（历史页用相机查单）的准入与相机通道规则。
 *
 * 纯逻辑、无 Android 依赖，便于单测钉死：
 * - 录像中直接拒绝，绝不为了查单打断取证画面；
 * - 空闲 / 异常停录时相机本来就没占用，打开即可；
 * - 只有「已开始工作、等待扫码」这一态工作台才真占着后置主摄，
 *   反查要开自己的预览就必须先让出通道，关掉后再绑回来。
 */
object LookupPolicy {

    /** 录像中点击反查时的提示 */
    const val BUSY_MESSAGE = "正在录像中，请先结束录制再扫码查单"

    /** 仅 [AppState.RECORDING] 禁止反查 */
    fun canOpen(state: AppState): Boolean = state != AppState.RECORDING

    /** 打开反查前是否需要工作台先 unbind 相机（只有等待扫码时相机是开着的） */
    fun shouldYieldCamera(state: AppState): Boolean = state == AppState.WAITING_WAYBILL

    /** 反查关闭后是否需要把工作台相机绑回来 */
    fun shouldResumeCamera(state: AppState): Boolean = state == AppState.WAITING_WAYBILL
}
