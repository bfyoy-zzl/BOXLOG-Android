package com.boxlog.app.update

/**
 * 语义化版本号比较（`v1.0.1` > `1.0.0`，`1.0.10` > `1.0.9`）。
 *
 * 只比较数字主体：
 * - 允许带 `v` / `V` 前缀、前后空白；
 * - 忽略 `+build` 构建元数据；
 * - `-beta` 之类的预发布后缀只保留主体数字参与比较（取证工具不需要预发布语义）；
 * - 缺失的段按 0 处理，因此 `1.0` == `1.0.0`。
 */
object VersionComparator {

    fun compare(left: String, right: String): Int {
        val a = numericParts(left)
        val b = numericParts(right)
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /** [candidate] 是否比 [current] 新 */
    fun isNewer(candidate: String, current: String): Boolean = compare(candidate, current) > 0

    private fun numericParts(version: String): List<Long> {
        val cleaned = version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
            .substringBefore('-')
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.split('.').map { segment ->
            // "0rc1" 这类脏段取前导数字，取不到就当 0，绝不因为脏 tag 抛异常
            segment.takeWhile { it.isDigit() }.toLongOrNull() ?: 0L
        }
    }
}
