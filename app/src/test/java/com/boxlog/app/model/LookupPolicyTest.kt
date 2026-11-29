package com.boxlog.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫码反查的准入规则。
 *
 * 这里钉死两件事，都是真机踩过的坑：
 * 1. 只有**正在录像**时才拒绝反查——其余状态一律放行（否则等待扫码时点反查没反应）；
 * 2. 只有 `WAITING_WAYBILL` 才需要让出 / 收回工作台相机——空闲态相机本来就没开，
 *    多调一次 unbind/rebind 只会把预览搞黑。
 */
class LookupPolicyTest {

    @Test
    fun testRecordingIsTheOnlyForbiddenState() {
        AppState.entries.forEach { state ->
            val allowed = LookupPolicy.canOpen(state)
            if (state == AppState.RECORDING) {
                assertFalse("录像中必须禁止反查，避免打断取证画面", allowed)
            } else {
                assertTrue("$state 应允许扫码反查", allowed)
            }
        }
    }

    @Test
    fun testBusyMessageIsUserFacing() {
        assertTrue(LookupPolicy.BUSY_MESSAGE.isNotBlank())
        assertTrue(
            "提示里要说清是因为正在录像",
            LookupPolicy.BUSY_MESSAGE.contains("录像")
        )
    }

    @Test
    fun testCameraIsYieldedOnlyWhileWaitingForWaybill() {
        assertEquals(
            setOf(AppState.WAITING_WAYBILL),
            AppState.entries.filter { LookupPolicy.shouldYieldCamera(it) }.toSet()
        )
    }

    @Test
    fun testCameraIsResumedOnlyWhileWaitingForWaybill() {
        assertEquals(
            setOf(AppState.WAITING_WAYBILL),
            AppState.entries.filter { LookupPolicy.shouldResumeCamera(it) }.toSet()
        )
    }

    /** 让出与收回必须成对：同一状态下要么都做，要么都不做，否则相机永久黑屏 */
    @Test
    fun testYieldAndResumeArePaired() {
        AppState.entries.forEach { state ->
            assertEquals(
                "$state 的让出与收回规则必须一致",
                LookupPolicy.shouldYieldCamera(state),
                LookupPolicy.shouldResumeCamera(state)
            )
        }
    }

    /** 空闲态打开反查：相机没被占用，不需要让出也不需要恢复 */
    @Test
    fun testIdleLookupTouchesNoCamera() {
        listOf(AppState.IDLE_STOPPED, AppState.ERROR_HALTED).forEach { state ->
            assertTrue(LookupPolicy.canOpen(state))
            assertFalse(LookupPolicy.shouldYieldCamera(state))
            assertFalse(LookupPolicy.shouldResumeCamera(state))
        }
    }
}
