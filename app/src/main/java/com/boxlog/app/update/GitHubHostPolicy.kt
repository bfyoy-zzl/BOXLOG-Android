package com.boxlog.app.update

/**
 * 下载跳转时的请求头策略（纯逻辑，可单测）。
 *
 * Release 附件的 `browser_download_url` 是 `github.com/.../releases/download/...`，
 * 请求会 302 到 `objects.githubusercontent.com` / `release-assets.githubusercontent.com`（S3）。
 * 这些 CDN 不认识 `Authorization`，带上会被判成签名冲突直接 400 / 403，
 * 所以**只有 GitHub 自己的主机**才允许附加 `Accept: application/vnd.github+json` 与 `Authorization`。
 */
internal object GitHubHostPolicy {

    private val GITHUB_HOSTS = setOf("api.github.com", "github.com", "www.github.com")

    fun shouldAttachGitHubHeaders(host: String): Boolean = normalize(host) in GITHUB_HOSTS

    /** 附件真正落地的 CDN 主机（供日志与单测断言，不参与请求头判断） */
    fun isCdn(host: String): Boolean {
        val normalized = normalize(host)
        return normalized.endsWith("githubusercontent.com") ||
            normalized.endsWith("amazonaws.com")
    }

    private fun normalize(host: String): String =
        host.trim().lowercase().removeSuffix(".")
}
