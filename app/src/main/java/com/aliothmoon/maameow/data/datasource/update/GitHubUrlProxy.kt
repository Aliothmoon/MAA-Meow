package com.aliothmoon.maameow.data.datasource.update

import java.net.URI

/**
 * GitHub 反代加速（gh-proxy 类服务）URL 改写。
 *
 * 拼接规则：`https://<proxy>/https://github.com/...`，即代理域名 + "/" + 原始 GitHub URL。
 * 代理域名为空或非法时原样返回，不启用加速。
 */
object GitHubUrlProxy {

    /** 合法域名：由点分隔的标签组成，标签为字母/数字/连字符，且不以连字符开头或结尾 */
    private val HOST_REGEX = Regex(
        "^([a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+[a-zA-Z]{2,}$"
    )

    /**
     * 规范化代理域名。
     *
     * URL 的协议与域名均不区分大小写，故统一输出小写规范形式：
     * - 去首尾空白与尾部 `/`
     * - 纯域名（不带协议）自动补 `https://` 前缀，如 `gh-proxy.com` → `https://gh-proxy.com`
     * - `http://` 自动升级为 `https://`，如 `http://gh-proxy.com` → `https://gh-proxy.com`
     * - 协议大小写不敏感，一律归一为小写 `https://`，如 `HTTPS://gh-proxy.com` → `https://gh-proxy.com`
     * - 域名大小写不敏感，一律归一为小写，如 `GH-PROXY.COM` → `gh-proxy.com`
     * - 其他协议（ftp 等）视为非法
     * - 补前缀后须为合法域名（含点、无空格与非法字符），否则返回 null
     */
    fun normalize(proxy: String): String? {
        var trimmed = proxy.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null

        // 去除已有协议，统一按小写 https 重建；遇到非 http/https 协议直接判非法
        val hostPart = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
            trimmed.contains("://") -> return null // 其他协议不支持
            else -> trimmed
        }
        // 协议与域名均不区分大小写，统一小写后再拼接，保证输出规范一致
        val normalized = "https://" + hostPart.lowercase()

        // 用标准库 URI 做严格解析，拒绝含空格、非法字符等畸形输入
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        // 严格校验域名格式，杜绝空格、非法字符、无点等无效输入
        if (!HOST_REGEX.matches(host)) return null
        // 代理域名不应携带路径/查询/片段，避免拼接出畸形 URL
        if (!uri.path.isNullOrEmpty() || uri.query != null || uri.fragment != null) return null

        return normalized
    }

    /**
     * 若 [proxy] 有效则把 [url] 改写为 `normalize(proxy) + "/" + url`，否则原样返回。
     */
    fun proxyify(url: String, proxy: String): String {
        val normalized = normalize(proxy) ?: return url
        return "$normalized/$url"
    }
}
