package com.aliothmoon.maameow.data.datasource.update

import android.net.Uri

/**
 * GitHub 反代加速（gh-proxy 类服务）URL 改写。
 *
 * 拼接规则：`https://<proxy>/https://github.com/...`，即代理域名 + "/" + 原始 GitHub URL。
 * 代理域名为空或非法时原样返回，不启用加速。
 */
object GitHubUrlProxy {

    /**
     * 规范化代理域名：去掉首尾空白与尾部 `/`。
     * 非空时须以 `https://` 开头且能被 [Uri] 解析，否则视为无效。
     */
    fun normalize(proxy: String): String? {
        val trimmed = proxy.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        // Uri.parse 对任意字符串都不抛异常，这里只做最基本的合法性校验
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        if (uri.host.isNullOrBlank()) return null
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
