package com.wizard.wmb.core.web

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale

/** 加密存储抽象：生产环境由 SecretStore（Android Keystore AES-GCM）实现，单测用内存实现 */
interface WebAccountStorage {
    fun put(key: String, value: String)
    fun get(key: String): String?
    fun remove(key: String)
}

/** 验证通过后的站点账号身份（不含任何 Cookie） */
data class WebAccountIdentity(
    val siteId: String,
    val login: String,
    val displayName: String = "",
    val avatarUrl: String = "",
    val verifiedAt: Long = 0L,
)

/** 站点登录状态 */
sealed interface WebAccountState {
    data object LoggedOut : WebAccountState
    data class LoggedIn(val identity: WebAccountIdentity) : WebAccountState
    data class Expired(
        val reason: String,
        val identity: WebAccountIdentity? = null,
        val expiredAt: Long = 0L,
    ) : WebAccountState
}

/**
 * 多站点网页账号会话管理：每站点独立的加密 Cookie 容器与登录状态。
 *
 * - Cookie 与身份只经 [WebAccountStorage] 加密落盘，类内不打印任何日志，也不向模型/工具输出暴露；
 * - 站点之间按 key 前缀与站点 id 隔离，互不串用；
 * - [cookieJarText] 产出网景格式文本，由宿主写入私有 0600 文件后再交给 curl 的 -b/-c；
 * - [loginRequirement] 是可供其他 Cookie 类工具复用的统一登录守卫。
 */
class WebAccountManager(
    private val storage: WebAccountStorage,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val _states = MutableStateFlow<Map<String, WebAccountState>>(emptyMap())

    /** 各站点登录状态；未出现在表里的站点视为未登录 */
    val states: StateFlow<Map<String, WebAccountState>> = _states.asStateFlow()

    init {
        synchronized(lock) {
            val initial = HashMap<String, WebAccountState>()
            for (site in WebAccountSites.ALL) initial[site.id] = loadState(site)
            _states.value = initial
        }
    }

    fun stateOf(siteId: String): WebAccountState {
        val id = normalize(siteId)
        return _states.value[id] ?: WebAccountState.LoggedOut
    }

    fun cookiesOf(siteId: String): List<WebCookie> {
        val id = normalize(siteId)
        return synchronized(lock) { WebCookieJar.parseJson(storage.get(JAR_KEY + id)) }
    }

    /**
     * 产出供容器 curl 使用的网景格式 Cookie 文本。
     * 仅在已登录且含站点声明的 HttpOnly 会话 Cookie 时返回，否则返回 null。
     */
    fun cookieJarText(siteId: String): String? {
        val site = WebAccountSites.byId(siteId) ?: return null
        return synchronized(lock) {
            val state = _states.value[site.id]
            if (state !is WebAccountState.LoggedIn) return null
            val cookies = WebCookieJar.parseJson(storage.get(JAR_KEY + site.id))
            if (!WebCookieJar.hasSessionCookie(cookies, site)) return null
            WebCookieJar.toNetscape(cookies)
        }
    }

    /** 验证通过后保存该站点的加密 Cookie 容器与身份，并置为已登录 */
    fun saveLogin(siteId: String, cookies: List<WebCookie>, identity: WebAccountIdentity) {
        val site = WebAccountSites.byId(siteId) ?: return
        if (!WebCookieJar.hasSessionCookie(cookies, site)) return
        synchronized(lock) {
            storage.put(JAR_KEY + site.id, WebCookieJar.toJson(cookies))
            val verifiedAt = if (identity.verifiedAt > 0L) identity.verifiedAt else nowMs()
            val meta = identity.copy(siteId = site.id, verifiedAt = verifiedAt)
            storage.put(
                IDENTITY_KEY + site.id,
                JSONObject()
                    .put("login", meta.login)
                    .put("displayName", meta.displayName)
                    .put("avatarUrl", meta.avatarUrl)
                    .put("verifiedAt", meta.verifiedAt)
                    .toString(),
            )
            storage.put(STATUS_KEY + site.id, STATUS_LOGGED_IN)
            _states.value = _states.value + (site.id to WebAccountState.LoggedIn(meta))
        }
    }

    /** 工具调用或验证发现会话失效时标记，保留加密 Cookie 以便用户重新登录时参考清理，但不再提供给工具 */
    fun markExpired(siteId: String, reason: String) {
        val site = WebAccountSites.byId(siteId) ?: return
        synchronized(lock) {
            val current = _states.value[site.id]
            if (current !is WebAccountState.LoggedIn) return
            val text = reason.ifBlank { "登录会话已失效" }
            storage.put(STATUS_KEY + site.id, STATUS_EXPIRED_PREFIX + text)
            _states.value = _states.value + (
                site.id to WebAccountState.Expired(text, current.identity, nowMs())
                )
        }
    }

    /** 退出登录：删除该站点的加密 Cookie、身份与状态，返回被清除的 Cookie 供 UI 清理 WebView */
    fun clearLogin(siteId: String): List<WebCookie> {
        val site = WebAccountSites.byId(siteId) ?: return emptyList()
        return synchronized(lock) {
            val cookies = WebCookieJar.parseJson(storage.get(JAR_KEY + site.id))
            storage.remove(JAR_KEY + site.id)
            storage.remove(IDENTITY_KEY + site.id)
            storage.remove(STATUS_KEY + site.id)
            _states.value = _states.value + (site.id to WebAccountState.LoggedOut)
            cookies
        }
    }

    /** 统一登录守卫：已登录返回 null；未登录或会话已失效返回结构化要求 */
    fun loginRequirement(
        siteId: String,
        action: String,
        query: String,
        engine: String = "",
        githubType: String = "",
    ): WebLoginRequirement? {
        val site = WebAccountSites.byId(siteId) ?: return null
        return WebLoginGate.requirement(site, stateOf(site.id), action, query, engine, githubType)
    }

    private fun loadState(site: WebAccountSite): WebAccountState {
        val metaRaw = storage.get(IDENTITY_KEY + site.id)
        val meta = parseIdentity(site.id, metaRaw)
        if (meta == null) return WebAccountState.LoggedOut
        val status = storage.get(STATUS_KEY + site.id).orEmpty()
        if (status.startsWith(STATUS_EXPIRED_PREFIX)) {
            return WebAccountState.Expired(status.removePrefix(STATUS_EXPIRED_PREFIX).ifBlank { "登录会话已失效" }, meta, 0L)
        }
        val cookies = WebCookieJar.parseJson(storage.get(JAR_KEY + site.id))
        if (!WebCookieJar.hasSessionCookie(cookies, site)) {
            return WebAccountState.Expired("缺少会话 Cookie", meta, 0L)
        }
        return WebAccountState.LoggedIn(meta)
    }

    private fun parseIdentity(siteId: String, raw: String?): WebAccountIdentity? {
        if (raw.isNullOrBlank()) return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val login = json.optString("login").trim()
        if (login.isEmpty()) return null
        return WebAccountIdentity(
            siteId = siteId,
            login = login,
            displayName = json.optString("displayName").ifBlank { login },
            avatarUrl = json.optString("avatarUrl"),
            verifiedAt = json.optLong("verifiedAt", 0L),
        )
    }

    private fun normalize(siteId: String): String = siteId.trim().lowercase(Locale.ROOT)

    private companion object {
        const val JAR_KEY = "web_account_jar_"
        const val IDENTITY_KEY = "web_account_identity_"
        const val STATUS_KEY = "web_account_status_"
        const val STATUS_LOGGED_IN = "logged_in"
        const val STATUS_EXPIRED_PREFIX = "expired:"
    }
}