package com.boxlog.app.recorder

/**
 * 当前绑定镜头的真实能力（每次绑定后从 `CameraInfo` 读出）。
 *
 * UI 靠它决定"哪些按钮该出现"：前置镜头没有闪光灯、多数也没有自动对焦，
 * 把按钮灰着放在那里只会让操作员反复去点。
 */
data class CameraCapabilities(
    /** 当前是前置镜头 */
    val isFront: Boolean = false,
    /** 有闪光灯（前置基本为 false） */
    val hasFlash: Boolean = false,
    /** 支持自动对焦（`CONTROL_AF_AVAILABLE_MODES` 里除 OFF 之外还有别的模式） */
    val supportsAutoFocus: Boolean = true,
    /** 相机自报的最小变焦比例（0.5 / 0.6 表示有超广角） */
    val minZoomRatio: Float = 1f,
    /** 相机自报的最大变焦比例 */
    val maxZoomRatio: Float = 1f,
    /** 相机是否已绑定（未绑定时上面的值都不可信） */
    val bound: Boolean = false
) {
    /** 是否存在可用的变焦区间（1x ~ 1x 的定焦机不要露出焦段栏） */
    val supportsZoom: Boolean get() = maxZoomRatio - minZoomRatio > 0.01f
}
