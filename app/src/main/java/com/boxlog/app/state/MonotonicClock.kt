package com.boxlog.app.state

/** 单调时钟抽象，便于单元测试注入假时钟（不受用户修改系统时间影响） */
fun interface MonotonicClock {
    fun nowMs(): Long
}

/** 默认实现：System.nanoTime 单调递增，Android / JVM 通用 */
object SystemUptimeClock : MonotonicClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}
