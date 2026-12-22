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
     * - 去首尾空白与尾部 `/`
     * - 纯域名（不带协议）自动补 `https://` 前缀，如 `gh-proxy.com` → `https://gh-proxy.com`
     * - 仅接受 `https://`；显式 `http://` 或其他协议视为非法
     * - 补前缀后须为合法域名（含点、无空格与非法字符），否则返回 null
     */
    fun normalize(proxy: String): String? {
        var trimmed = proxy.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null

        // 未带协议时自动补 https://；已带协议则校验协议
        trimmed = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains("://") -> return null // 仅接受 https，拒绝 http:// 及其他协议
            else -> "https://$trimmed"
        }

        // 用标准库 URI 做严格解析，拒绝含空格、非法字符等畸形输入
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        // 严格校验域名格式，杜绝空格、非法字符、无点等无效输入
        if (!HOST_REGEX.matches(host)) return null
        // 代理域名不应携带路径/查询/片段，避免拼接出畸形 URL
        if (!uri.path.isNullOrEmpty() || uri.query != null || uri.fragment != null) return null

        return trimmed
    }

    /**
     * 若 [proxy] 有效则把 [url] 改写为 `normalize(proxy) + "/" + url`，否则原样返回。
     */
    fun proxyify(url: String, proxy: String): String {
        val normalized = normalize(proxy) ?: return url
        return "$normalized/$url"
    }
}
