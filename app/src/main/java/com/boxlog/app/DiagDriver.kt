package com.boxlog.app

/**
 * 调试构建专用：受控自检脚本的触发开关。
 *
 * 真机取证时 MIUI 会拦截 `adb shell input`（缺少 INJECT_EVENTS），无法脚本点击，
 * 因此需要一条"由 Intent 驱动、与按钮点击完全同一条代码路径"的自动流程，
 * 用来在无人操作的情况下拍下实时预览、并复现旋转/镜像开关。
 *
 * 只在 `BuildConfig.DEBUG` 下被读取，Release 包永远处于待命状态。
 */
object DiagDriver {

    /** `am start ... --ez diag_run true` 时置位，工作台消费一次后清掉 */
    @Volatile
    var pending: Boolean = false

    /** 每一步之间的等待，便于外部抓图（毫秒） */
    const val STEP_DELAY_MS: Long = 5_000L
}
