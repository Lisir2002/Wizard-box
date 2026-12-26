package com.wizard.wmb.data

import com.wizard.wmb.core.web.WebAccountSite
import com.wizard.wmb.core.web.WebAccountSites
import com.wizard.wmb.core.web.WebCookie
import com.wizard.wmb.core.web.WebCookieJar
import com.wizard.wmb.net.SecretStore
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** SecretStore 支撑的加密存储：Cookie 容器与身份只落在应用私有目录的密文里 */
class SecretWebAccountStorage(private val secretStore: SecretStore) : com.wizard.wmb.core.web.WebAccountStorage {
    override fun put(key: String, value: String) = secretStore.put(key, value)
    override fun get(key: String): String? = secretStore.get(key)
    override fun remove(key: String) = secretStore.remove(key)
}

/**
 * 把网景格式 Cookie 文本写入宿主机工作区（对应容器 /root/.cache/wizard-web/<site>.cookies）。
 *
 * - 直接由应用进程写文件，Cookie 内容绝不经过任何命令行参数或日志；
 * - 文件权限收紧为 0600（目录 0700），仅应用 UID / 同 UID 的容器进程可读；
 * - 返回容器视角的路径，供 ContainerHttp 的 cookieJarPath 以 `--cookie/--cookie-jar` 引用。
 */
object WebAccountFiles {

    private val SITE_ID = Regex("^[a-z0-9-]{1,32}$")

    fun writeCookieJar(workspaceRoot: File, siteId: String, jarText: String): String? {
        val id = siteId.trim().lowercase()
        if (!SITE_ID.matches(id) || jarText.isBlank()) return null
        return runCatching {
            val dir = File(workspaceRoot, ".cache/wizard-web")
            if (!dir.exists() && !dir.mkdirs()) return null
            restrict(dir, "rwx------")
            val target = File(dir, "$id.cookies")
            val tmp = File(dir, ".$id.cookies.${System.nanoTime()}.tmp")
            tmp.writeText(jarText, Charsets.UTF_8)
            restrict(tmp, "rw-------")
            if (target.exists() && !target.delete()) {
                tmp.delete()
                return null
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            restrict(target, "rw-------")
            WebAccountSites.cookieJarContainerPath(id)
        }.getOrNull()
    }

    fun deleteCookieJar(workspaceRoot: File, siteId: String) {
        val id = siteId.trim().lowercase()
        if (!SITE_ID.matches(id)) return
        runCatching { File(workspaceRoot, WebAccountSites.cookieJarHostRelativePath(id)).delete() }
    }

    /**
     * 维护容器可见的非敏感登录状态文件（.cache/wizard-web/<site>.status，0600），
     * 内容仅为 `logged_in` 或 `expired:<原因>`，绝不写入 Cookie 明文。
     */
    fun writeStatus(workspaceRoot: File, siteId: String, status: String): Boolean {
        val id = siteId.trim().lowercase()
        if (!SITE_ID.matches(id)) return false
        val safe = status.replace('\n', ' ').replace('\r', ' ').trim().take(120)
        if (safe.isEmpty()) return false
        return runCatching {
            val dir = File(workspaceRoot, ".cache/wizard-web")
            if (!dir.exists() && !dir.mkdirs()) return false
            restrict(dir, "rwx------")
            val target = File(dir, "$id.status")
            val tmp = File(dir, ".$id.status.${System.nanoTime()}.tmp")
            tmp.writeText(safe, Charsets.UTF_8)
            restrict(tmp, "rw-------")
            if (target.exists() && !target.delete()) {
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return false
            }
            restrict(target, "rw-------")
            true
        }.getOrDefault(false)
    }

    fun deleteStatus(workspaceRoot: File, siteId: String) {
        val id = siteId.trim().lowercase()
        if (!SITE_ID.matches(id)) return
        runCatching { File(workspaceRoot, ".cache/wizard-web/$id.status").delete() }
    }

    private fun restrict(file: File, mode: String) {
        val posix = runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
        }.isSuccess
        if (posix) return
        // 非 POSIX 文件系统回退：仅属主可读写，去除组与其他用户权限
        runCatching {
            file.setExecutable(false, false)
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }
}

/**
 * WebView CookieManager 桥接：提取（含 HttpOnly 会话 Cookie）与清理指定站点 Cookie。
 * 只返回 Cookie 头字符串给调用方流转，不写日志。
 */
object WebAccountCookieBridge {

    data class CapturedCookies(
        val header: String,
        val includeHttpOnly: Boolean,
        val names: List<String>,
    )

    /**
     * 从 WebView CookieManager 提取站点 Cookie。
     *
     * 公开 SDK 的 getCookie(url) 不会返回 HttpOnly Cookie，而 GitHub 的 user_session 等会话 Cookie
     * 正是 HttpOnly；这里先 flush() 让内存 Cookie 落盘，再通过框架保留的两参 getCookie(url, true)
     * 读取含 HttpOnly 的完整 Cookie 集合；若系统屏蔽该隐藏接口则退回公开接口并标记 includeHttpOnly=false，
     * 由上层依据「必须含会话 Cookie」的校验给出明确失败提示，而不是拿不完整 Cookie 冒充登录。
     */
    fun extract(site: WebAccountSite): CapturedCookies {
        val manager = android.webkit.CookieManager.getInstance()
        runCatching { manager.flush() }
        val probeUrl = "https://" + site.cookieDomain + "/"
        val withHttpOnly = runCatching {
            val method = android.webkit.CookieManager::class.java.getDeclaredMethod(
                "getCookie",
                String::class.java,
                Boolean::class.javaPrimitiveType,
            )
            method.isAccessible = true
            (method.invoke(manager, probeUrl, true) as? String).orEmpty()
        }.getOrNull().orEmpty()
        val header: String
        val includeHttpOnly: Boolean
        if (withHttpOnly.isNotBlank()) {
            header = withHttpOnly
            includeHttpOnly = true
        } else {
            header = runCatching { manager.getCookie(probeUrl).orEmpty() }.getOrDefault("")
            includeHttpOnly = false
        }
        val parsed = WebCookieJar.parseCookieHeader(header, site)
        return CapturedCookies(header = header, includeHttpOnly = includeHttpOnly, names = parsed.map { it.name })
    }

    /** 退出登录：清理该站点在 WebView 里的 Cookie（含 HttpOnly 会话 Cookie）并落盘 */
    fun clearSiteCookies(site: WebAccountSite, cookies: List<WebCookie>) {
        val manager = android.webkit.CookieManager.getInstance()
        val names = LinkedHashSet<String>()
        cookies.forEach { names += it.name }
        names += site.sessionCookieNames
        // 常见会话/偏好 Cookie 兜底清理，即便加密存储中已丢失也可退出干净
        if (site.id == WebAccountSites.GITHUB_ID) {
            names += listOf("logged_in", "dotcom_user", "_gh_sess", "_octo", "user_session", "__Host-user_session_same_site", "tz", "_device_id")
        }
        val base = "https://" + site.cookieDomain + "/"
        for (name in names) {
            if (!WebCookieJar.isSafeName(name)) continue
            // host-only 与父域两种写法都清一次，兼容 WebView 实际落下的域属性
            runCatching { manager.setCookie(base, "$name=; Max-Age=0; Path=/; Secure") }
            runCatching { manager.setCookie(base, "$name=; Max-Age=0; Path=/; Domain=." + site.cookieDomain + "; Secure") }
        }
        runCatching { manager.flush() }
    }
}