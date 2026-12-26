package com.wizard.wmb.core.web

import java.util.Locale

/**
 * 一个支持网页登录的站点配置。
 *
 * 登录中心、Cookie 会话与工具守卫全部围绕这份配置工作：新增站点只需要补充一条配置，
 * 不需要为每个站点复制 Cookie 存储、登录守卫或容器注入逻辑。
 */
data class WebAccountSite(
    /** 站点的稳定标识，同时用于加密存储键与容器内 Cookie 文件名 */
    val id: String,
    val displayName: String,
    /** 登录页入口地址，必须是 HTTPS 且位于白名单域名内 */
    val loginUrl: String,
    /** 允许主框架导航的域名白名单；子域名自动放行 */
    val allowedHosts: List<String>,
    /** Cookie 归属域（Cookie 文件中按 host-only 记录） */
    val cookieDomain: String,
    /** 登录会话 Cookie 名（HttpOnly），用来验证登录态并阻止只带 logged_in 之类标记的假会话 */
    val sessionCookieNames: Set<String>,
    val userAgent: String,
    /** 登录后用于验证身份并读取登录名的页面地址 */
    val identityProbeUrl: String,
) {
    fun allowsHost(host: String): Boolean {
        val normalized = host.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (normalized.isEmpty()) return false
        return allowedHosts.any { allowed ->
            val base = allowed.lowercase(Locale.ROOT)
            normalized == base || normalized.endsWith("." + base)
        }
    }

    /**
     * 主框架导航校验：仅 HTTPS、主机在白名单内，拒绝 userInfo、非 443 端口、空白与控制字符。
     * 不要求路径是 ASCII，避免把带中文查询串的合法地址误拦。
     */
    fun isAllowedNavigationUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096) return false
        if (trimmed.any { it.isWhitespace() || it < ' ' || it == '\u007f' }) return false
        val match = HTTPS_URL.matchEntire(trimmed) ?: return false
        val host = match.groupValues[1]
        val port = match.groupValues[2]
        if (port.isNotEmpty() && port != "443") return false
        return allowsHost(host)
    }

    private companion object {
        val HTTPS_URL = Regex("^https://([A-Za-z0-9.-]+)(?::(\\d{1,5}))?(?:[/?#].*)?$", RegexOption.IGNORE_CASE)
    }
}

/** 首期站点与共享常量；后续站点在此登记即可获得同样的登录中心与 Cookie 会话能力 */
object WebAccountSites {

    const val GITHUB_ID = "github"

    /** WebView 与容器 curl 统一使用的 User-Agent，避免两套会话因 UA 不一致被站点区别对待 */
    const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    /** 容器内 Cookie 文件目录（对应宿主机工作区 .cache/wizard-web） */
    const val COOKIE_DIR_IN_CONTAINER = "/root/.cache/wizard-web"

    val GITHUB: WebAccountSite = WebAccountSite(
        id = GITHUB_ID,
        displayName = "GitHub",
        loginUrl = "https://github.com/login",
        allowedHosts = listOf("github.com"),
        cookieDomain = "github.com",
        sessionCookieNames = setOf("user_session", "__Host-user_session_same_site"),
        userAgent = BROWSER_USER_AGENT,
        identityProbeUrl = "https://github.com/",
    )

    val ALL: List<WebAccountSite> = listOf(GITHUB)

    fun byId(siteId: String): WebAccountSite? {
        val id = siteId.trim().lowercase(Locale.ROOT)
        return ALL.firstOrNull { it.id == id }
    }

    /** 容器视角下的私有 Cookie 文件路径 */
    fun cookieJarContainerPath(siteId: String): String =
        COOKIE_DIR_IN_CONTAINER + "/" + siteId.trim().lowercase(Locale.ROOT) + ".cookies"

    /** 宿主机工作区内的相对路径（工作区根目录绑定到容器 /root） */
    fun cookieJarHostRelativePath(siteId: String): String =
        ".cache/wizard-web/" + siteId.trim().lowercase(Locale.ROOT) + ".cookies"
}