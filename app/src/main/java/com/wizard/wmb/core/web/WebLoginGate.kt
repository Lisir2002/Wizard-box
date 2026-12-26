package com.wizard.wmb.core.web

import org.json.JSONObject

/** 工具因缺少登录态被拦截的原因 */
enum class WebLoginReason(val wire: String, val label: String) {
    NotLoggedIn("not_logged_in", "尚未登录"),
    SessionExpired("session_expired", "登录会话已失效"),
    SessionCookieMissing("session_cookie_missing", "未读取到会话 Cookie"),
}

/**
 * 结构化登录要求：工具守卫在需要登录态但当前不可用时构造它，
 * 同时产出给模型看的结构化输出与给对话流渲染的卡片信封。
 */
data class WebLoginRequirement(
    val siteId: String,
    val siteName: String,
    val reason: WebLoginReason,
    /** 被拦截的动作，如「代码搜索」 */
    val action: String,
    /** 原始查询，用于用户点击「已登录，继续搜索」后重新发起 */
    val query: String,
    val engine: String = "github",
    val githubType: String = "",
) {
    val entry: String get() = "设置 → 网页账号 → " + siteName

    val title: String get() = "需要登录 " + siteName

    val reasonText: String
        get() = when (reason) {
            WebLoginReason.NotLoggedIn -> "「" + action + "」需要 " + siteName + " 登录态，请先登录后再搜索"
            WebLoginReason.SessionExpired -> siteName + " 登录会话已失效，请重新登录后再搜索"
            WebLoginReason.SessionCookieMissing -> "未读取到 " + siteName + " 的会话 Cookie，请重新登录"
        }

    /** 用户点击「已登录，继续搜索」后作为新的用户消息发出的继续指令，保留引擎与类型提示 */
    val continuePrompt: String
        get() {
            val hints = ArrayList<String>()
            if (engine.isNotBlank()) hints += "engine=" + engine
            if (githubType.isNotBlank() && githubType != "auto") hints += "github_type=" + githubType
            val suffix = if (hints.isEmpty()) "" else "（" + hints.joinToString("，") + "）"
            return "已登录 " + siteName + "，继续搜索：" + query + suffix
        }
}

/** 登录中心一次「提取 Cookie → 验证账号」尝试的结果 */
sealed interface WebLoginOutcome {
    data class Success(val identity: WebAccountIdentity) : WebLoginOutcome
    data class Failure(val reason: WebLoginReason, val message: String) : WebLoginOutcome
}

/** 对话流中登录卡片的可渲染形态（由工具结果的 artifact 信封解析而来，不依赖模型文本） */
data class WebLoginCard(
    val siteId: String,
    val siteName: String,
    val reason: WebLoginReason,
    val action: String,
    val query: String,
    val engine: String,
    val githubType: String,
    val entry: String,
) {
    val title: String get() = "需要登录 " + siteName

    val reasonText: String
        get() = when (reason) {
            WebLoginReason.NotLoggedIn -> "「" + action + "」需要 " + siteName + " 登录态"
            WebLoginReason.SessionExpired -> siteName + " 登录会话已失效，请重新登录"
            WebLoginReason.SessionCookieMissing -> "未读取到 " + siteName + " 的会话 Cookie，请重新登录"
        }

    val continuePrompt: String
        get() = WebLoginRequirement(siteId, siteName, reason, action, query, engine, githubType).continuePrompt
}

/**
 * 网页登录守卫与结构化信封。
 *
 * 所有需要 Cookie 会话的工具（当前是 web_search 的 GitHub 代码搜索，后续可扩展）共用这套守卫：
 * 调用前检查站点状态，未登录或已失效时返回 login_required，不编造任何结果。
 */
object WebLoginGate {

    const val CARD_SCHEMA = "wizard.login_card/v1"
    const val ENTRY_PAGE = "web_accounts"

    /** 已登录返回 null；未登录或已失效返回结构化登录要求 */
    fun requirement(
        site: WebAccountSite,
        state: WebAccountState,
        action: String,
        query: String,
        engine: String = "",
        githubType: String = "",
    ): WebLoginRequirement? = when (state) {
        is WebAccountState.LoggedIn -> null
        is WebAccountState.Expired -> WebLoginRequirement(
            siteId = site.id,
            siteName = site.displayName,
            reason = WebLoginReason.SessionExpired,
            action = action,
            query = query,
            engine = engine,
            githubType = githubType,
        )
        WebAccountState.LoggedOut -> WebLoginRequirement(
            siteId = site.id,
            siteName = site.displayName,
            reason = WebLoginReason.NotLoggedIn,
            action = action,
            query = query,
            engine = engine,
            githubType = githubType,
        )
    }

    fun missingSessionCookie(
        site: WebAccountSite,
        action: String,
        query: String,
        engine: String = "",
        githubType: String = "",
    ): WebLoginRequirement = WebLoginRequirement(
        siteId = site.id,
        siteName = site.displayName,
        reason = WebLoginReason.SessionCookieMissing,
        action = action,
        query = query,
        engine = engine,
        githubType = githubType,
    )

    /** 给对话流渲染的确定性卡片信封，随工具结果 artifact 持久化 */
    fun artifact(req: WebLoginRequirement): String = JSONObject()
        .put("schema", CARD_SCHEMA)
        .put("site", req.siteId)
        .put("site_name", req.siteName)
        .put("reason", req.reason.wire)
        .put("reason_text", req.reasonText)
        .put("action", req.action)
        .put("query", req.query)
        .put("engine", req.engine)
        .put("github_type", req.githubType)
        .put("entry", req.entry)
        .put("entry_page", ENTRY_PAGE)
        .toString()

    /** 给模型的工具输出：人读说明 + 结构化 login_required（站点、原因、入口），并明确禁止编造结果 */
    fun output(req: WebLoginRequirement): String {
        val payload = JSONObject().put(
            "login_required",
            JSONObject()
                .put("site", req.siteId)
                .put("site_name", req.siteName)
                .put("reason", req.reason.wire)
                .put("reason_text", req.reasonText)
                .put("entry", req.entry)
                .put("entry_page", ENTRY_PAGE)
                .put("action", req.action)
                .put("query", req.query)
                .put(
                    "next_step",
                    "需要用户在「" + req.entry + "」或对话卡片中登录 " + req.siteName +
                        "；登录完成后由用户点击「已登录，继续搜索」重新发起，不要编造搜索结果，也不要自动重试。",
                ),
        )
        return "login_required：需要先登录 " + req.siteName + " 才能继续「" + req.action + "」，本次未返回任何搜索结果，禁止编造结果。\n" +
            payload.toString()
    }

    /** 从工具 artifact 解析登录卡片；不是登录卡片返回 null */
    fun parseArtifact(raw: String): WebLoginCard? {
        if (raw.isBlank()) return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (json.optString("schema") != CARD_SCHEMA) return null
        val site = json.optString("site").trim()
        if (site.isEmpty()) return null
        val reason = WebLoginReason.entries.firstOrNull { it.wire == json.optString("reason") } ?: WebLoginReason.NotLoggedIn
        val siteName = json.optString("site_name").ifBlank { site }
        return WebLoginCard(
            siteId = site,
            siteName = siteName,
            reason = reason,
            action = json.optString("action"),
            query = json.optString("query"),
            engine = json.optString("engine"),
            githubType = json.optString("github_type"),
            entry = json.optString("entry").ifBlank { "设置 → 网页账号 → " + siteName },
        )
    }
}