package com.wizard.wmb.core.web

import com.wizard.wmb.data.WebAccountFiles
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class WebAccountCoreTest {

    private class MemoryStorage : WebAccountStorage {
        val data = HashMap<String, String>()
        override fun put(key: String, value: String) {
            data[key] = value
        }
        override fun get(key: String): String? = data[key]
        override fun remove(key: String) {
            data.remove(key)
        }
    }

    private val site = WebAccountSites.GITHUB
    private val githubCookieHeader =
        "logged_in=yes; dotcom_user=octocat; _gh_sess=sess%2Babc; user_session=us%2F123; __Host-user_session_same_site=hs%3D9"

    @Test
    fun 站点配置仅允许HTTPS与白名单域名() {
        assertTrue(site.isAllowedNavigationUrl("https://github.com/login"))
        assertTrue(site.isAllowedNavigationUrl("https://github.com/sessions/verified-device?return_to=https%3A%2F%2Fgithub.com%2F"))
        assertTrue(site.isAllowedNavigationUrl("https://gist.github.com/octocat"))
        assertTrue(site.isAllowedNavigationUrl("https://github.com/login?q=中文查询"))
        assertTrue(site.isAllowedNavigationUrl("https://github.com:443/login"))
        assertFalse(site.isAllowedNavigationUrl("http://github.com/login"))
        assertFalse(site.isAllowedNavigationUrl("https://github.com.evil.example/login"))
        assertFalse(site.isAllowedNavigationUrl("https://evilgithub.com/login"))
        assertFalse(site.isAllowedNavigationUrl("https://github.com@evil.example/login"))
        assertFalse(site.isAllowedNavigationUrl("https://github.com:8443/login"))
        assertFalse(site.isAllowedNavigationUrl("javascript:alert(1)"))
        assertFalse(site.isAllowedNavigationUrl("file:///etc/passwd"))
        assertFalse(site.isAllowedNavigationUrl("https://github.com/login with space"))
        assertFalse(site.isAllowedNavigationUrl(""))
        assertEquals("github", WebAccountSites.byId(" GitHub ")?.id)
        assertNull(WebAccountSites.byId("gitlab"))
        assertEquals("/root/.cache/wizard-web/github.cookies", WebAccountSites.cookieJarContainerPath("github"))
    }

    @Test
    fun 解析Cookie头并标记HttpOnly会话Cookie() {
        val cookies = WebCookieJar.parseCookieHeader(githubCookieHeader, site)
        assertEquals(5, cookies.size)
        assertTrue(WebCookieJar.hasSessionCookie(cookies, site))
        assertEquals(listOf("user_session", "__Host-user_session_same_site"), WebCookieJar.sessionCookieNames(cookies, site))
        val session = cookies.first { it.name == "user_session" }
        assertTrue(session.httpOnly)
        assertEquals("us%2F123", session.value)
        assertEquals("github.com", session.domain)
        assertTrue(session.secure)
        assertTrue(session.hostOnly)
        assertFalse(cookies.first { it.name == "logged_in" }.httpOnly)
        // 只带非 HttpOnly 的登录标记不算有效会话
        val fake = WebCookieJar.parseCookieHeader("logged_in=yes; dotcom_user=octocat", site)
        assertFalse(WebCookieJar.hasSessionCookie(fake, site))
        // 缺值/非法名/换行注入被丢弃
        val dirty = WebCookieJar.parseCookieHeader("good=1; =bad; bad name=2; evil=abc\ndef", site)
        assertEquals(listOf("good"), dirty.map { it.name })
    }

    @Test
    fun 生成网景Cookie文件且含HttpOnly前缀与合法制表符结构() {
        val cookies = WebCookieJar.parseCookieHeader(githubCookieHeader, site)
        val text = WebCookieJar.toNetscape(cookies)
        val lines = text.trim().split("\n")
        assertTrue(lines[0].startsWith("# Netscape HTTP Cookie File"))
        val sessionLine = lines.first { it.contains("user_session\t") }
        assertTrue(sessionLine.startsWith("#HttpOnly_github.com\tFALSE\t/\tTRUE\t0\tuser_session\tus%2F123"))
        val plainLine = lines.first { it.contains("logged_in\t") }
        assertFalse(plainLine.startsWith("#HttpOnly_"))
        assertTrue(plainLine.startsWith("github.com\tFALSE\t/\tTRUE\t0\tlogged_in\tyes"))
        // 每个 Cookie 行的字段数固定为 7（可被 curl 解析）
        val cookieLines = lines.filter { !it.startsWith("# ") && it.isNotBlank() }
        assertEquals(cookies.size, cookieLines.size)
        cookieLines.forEach { line ->
            val fields = line.removePrefix("#HttpOnly_").split('\t')
            assertEquals(7, fields.size)
        }
        // JSON 往返不丢字段
        val round = WebCookieJar.parseJson(WebCookieJar.toJson(cookies))
        assertEquals(cookies.map { it.name to it.value }, round.map { it.name to it.value })
        assertEquals(cookies.map { it.httpOnly }, round.map { it.httpOnly })
        assertTrue(WebCookieJar.parseJson("not json").isEmpty())
    }

    @Test
    fun 账号管理器加密存储登录态并跨实例恢复() {
        val storage = MemoryStorage()
        var now = 1_000L
        val manager = WebAccountManager(storage, nowMs = { now })
        assertEquals(WebAccountState.LoggedOut, manager.stateOf("github"))
        assertNull(manager.cookieJarText("github"))

        val cookies = WebCookieJar.parseCookieHeader(githubCookieHeader, site)
        manager.saveLogin("github", cookies, WebAccountIdentity("github", "octocat", "The Octocat"))
        assertTrue(manager.stateOf("github") is WebAccountState.LoggedIn)
        assertEquals("octocat", (manager.stateOf("github") as WebAccountState.LoggedIn).identity.login)
        val jar = manager.cookieJarText("github")
        assertNotNull(jar)
        assertTrue(jar!!.contains("#HttpOnly_github.com"))
        // 持久化内容不含明文键名，只是加密存储抽象写入的密文键值
        assertTrue(storage.data.keys.any { it.startsWith("web_account_jar_github") })
        // 不含会话 Cookie 的保存被拒绝，避免假登录
        val bad = MemoryStorage()
        val badManager = WebAccountManager(bad)
        badManager.saveLogin("github", WebCookieJar.parseCookieHeader("logged_in=yes", site), WebAccountIdentity("github", "fake"))
        assertEquals(WebAccountState.LoggedOut, badManager.stateOf("github"))
        assertTrue(bad.data.isEmpty())

        // 新实例从存储恢复为已登录
        val restored = WebAccountManager(storage, nowMs = { now + 10 })
        assertTrue(restored.stateOf("github") is WebAccountState.LoggedIn)
        assertEquals("octocat", (restored.stateOf("github") as WebAccountState.LoggedIn).identity.login)

        // 标记失效：不再向工具提供 Cookie，状态保留上次账号
        restored.markExpired("github", "登录会话已失效")
        val expired = restored.stateOf("github")
        assertTrue(expired is WebAccountState.Expired)
        assertEquals("octocat", (expired as WebAccountState.Expired).identity?.login)
        assertNull(restored.cookieJarText("github"))
        val reopened = WebAccountManager(storage)
        assertTrue(reopened.stateOf("github") is WebAccountState.Expired)

        // 退出登录：清除全部存储并返回旧 Cookie 供清理 WebView
        val cleared = restored.clearLogin("github")
        assertEquals(cookies.size, cleared.size)
        assertEquals(WebAccountState.LoggedOut, restored.stateOf("github"))
        assertTrue(storage.data.keys.none { it.contains("github") })
        assertNull(restored.cookieJarText("github"))
    }

    @Test
    fun 登录守卫产出结构化login_required与确定性卡片() {
        val manager = WebAccountManager(MemoryStorage())
        val notLogged = manager.loginRequirement("github", "代码搜索", "登录功能实现", "github", "code")
        assertNotNull(notLogged)
        assertEquals("github", notLogged!!.siteId)
        assertEquals(WebLoginReason.NotLoggedIn, notLogged.reason)
        assertEquals("设置 → 网页账号 → GitHub", notLogged.entry)

        val output = WebLoginGate.output(notLogged)
        assertTrue(output.startsWith("login_required："))
        val json = JSONObject(output.substringAfter("\n"))
        val payload = json.getJSONObject("login_required")
        assertEquals("github", payload.getString("site"))
        assertEquals("not_logged_in", payload.getString("reason"))
        assertEquals("设置 → 网页账号 → GitHub", payload.getString("entry"))
        assertEquals("代码搜索", payload.getString("action"))
        assertTrue(payload.getString("next_step").contains("不要编造"))
        assertFalse(output.contains("http"))

        // 卡片信封可解析回确定性卡片（不依赖模型文本）
        val artifact = WebLoginGate.artifact(notLogged)
        val card = WebLoginGate.parseArtifact(artifact)
        assertNotNull(card)
        assertEquals("需要登录 GitHub", card!!.title)
        assertEquals("github", card.siteId)
        assertEquals(WebLoginReason.NotLoggedIn, card.reason)
        assertTrue(card.reasonText.contains("代码搜索"))
        assertEquals("已登录 GitHub，继续搜索：登录功能实现（engine=github，github_type=code）", card.continuePrompt)
        assertNull(WebLoginGate.parseArtifact("{\"kind\":\"math\"}"))
        assertNull(WebLoginGate.parseArtifact("not-json"))

        // 会话失效状态给出不同原因
        val cookies = WebCookieJar.parseCookieHeader(githubCookieHeader, site)
        manager.saveLogin("github", cookies, WebAccountIdentity("github", "octocat"))
        assertNull(manager.loginRequirement("github", "代码搜索", "q"))
        manager.markExpired("github", "登录会话已失效")
        val expired = manager.loginRequirement("github", "代码搜索", "q", "github", "code")
        assertEquals(WebLoginReason.SessionExpired, expired?.reason)
        assertTrue(WebLoginGate.parseArtifact(WebLoginGate.artifact(expired!!))!!.reasonText.contains("已失效"))
        // 缺少会话 Cookie 的原因可单独构造
        val missing = WebLoginGate.missingSessionCookie(site, "代码搜索", "q", "github", "code")
        assertEquals(WebLoginReason.SessionCookieMissing, WebLoginGate.parseArtifact(WebLoginGate.artifact(missing))!!.reason)
    }

    @Test
    fun 私有Cookie文件权限为0600且不写入命令行() {
        val root = Files.createTempDirectory("wmb-web-account-").toFile()
        val cookies = WebCookieJar.parseCookieHeader(githubCookieHeader, site)
        val containerPath = WebAccountFiles.writeCookieJar(root, "github", WebCookieJar.toNetscape(cookies))
        assertEquals("/root/.cache/wizard-web/github.cookies", containerPath)
        val file = File(root, ".cache/wizard-web/github.cookies")
        assertTrue(file.isFile)
        val perms = Files.getPosixFilePermissions(file.toPath())
        assertEquals(PosixFilePermissions.fromString("rw-------"), perms)
        val dirPerms = Files.getPosixFilePermissions(file.parentFile.toPath())
        assertEquals(PosixFilePermissions.fromString("rwx------"), dirPerms)
        assertTrue(file.readText().contains("#HttpOnly_github.com"))
        // 站点 id 非法时拒绝写入
        assertNull(WebAccountFiles.writeCookieJar(root, "../evil", "x"))
        WebAccountFiles.deleteCookieJar(root, "github")
        assertFalse(file.exists())
        root.deleteRecursively()
    }

    @Test
    fun 非敏感登录状态文件供容器守卫且权限0600() {
        val root = Files.createTempDirectory("wmb-web-status-").toFile()
        assertTrue(WebAccountFiles.writeStatus(root, "github", "logged_in"))
        val file = File(root, ".cache/wizard-web/github.status")
        assertTrue(file.isFile)
        assertEquals("logged_in", file.readText())
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file.toPath()))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parentFile.toPath())))
        assertTrue(WebAccountFiles.writeStatus(root, "github", "expired:登录会话已失效"))
        assertEquals("expired:登录会话已失效", file.readText())
        // 状态文本不允许多行/超长，且不包含 Cookie 明文
        assertTrue(WebAccountFiles.writeStatus(root, "github", "logged_in\nsecret"))
        assertFalse(file.readText().contains("\n"))
        assertFalse(WebAccountFiles.writeStatus(root, "../evil", "logged_in"))
        WebAccountFiles.deleteStatus(root, "github")
        assertFalse(file.exists())
        root.deleteRecursively()
    }
}
