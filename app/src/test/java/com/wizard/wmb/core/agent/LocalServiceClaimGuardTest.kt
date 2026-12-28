package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalServiceClaimGuardTest {

    @Test
    fun `识别截图里的服务成功结论并抽取端口与数据库探测项`() {
        val reply = """
            ✅ 服务已重启完成：
            | 服务 | 状态 | 说明 |
            | MariaDB | ✅ 保持运行 | 本就正常（mysqld is socket 就绪），无需重启 |
            | PHP 网站 | ✅ 已重启 | 新进程 PID 6373 监听 0.0.0.0:8080 |
            验证结果：
            - 首页 http://127.0.0.1:8080/ → 200
            - 数据库接口 api.php?action=prizes → 200（8 个奖项，DB 连接正常）
        """.trimIndent()
        val claim = LocalServiceClaimGuard.analyze(reply)
        assertNotNull(claim)
        assertTrue(claim!!.checkHttp)
        assertTrue(claim.checkMariadb)
        assertTrue(claim.ports.contains(8080))
        assertTrue(claim.urls.any { it.contains("127.0.0.1:8080") })
        val script = LocalServiceClaimGuard.buildProbeScript(claim)
        assertTrue(script.contains("mariadb-admin"))
        assertTrue(script.contains("probe_http"))
        assertTrue(script.contains("HTTP_OK_0"))
    }

    @Test
    fun `生成的探测脚本可被真实sh通过语法检查`() {
        val claim = LocalServiceClaimGuard.analyze(
            "MariaDB 保持运行，PHP 网站已重启，监听 0.0.0.0:8080，首页 http://127.0.0.1:8080/ → 200",
        )!!
        val script = LocalServiceClaimGuard.buildProbeScript(claim)
        val file = java.io.File.createTempFile("wmb-probe", ".sh")
        try {
            file.writeText(script)
            val proc = ProcessBuilder("/bin/sh", "-n", file.absolutePath).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertTrue("探测脚本语法错误：" + out + "\n" + script, proc.waitFor() == 0)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `含糊的成功结论默认探测8080`() {
        val claim = LocalServiceClaimGuard.analyze("服务已重启完成，现在可以访问了")
        assertNotNull(claim)
        assertTrue(claim!!.checkHttp)
        assertTrue(claim.urls.contains("http://127.0.0.1:8080/"))
    }

    @Test
    fun `如实报告失败与普通任务完成不会误触发`() {
        assertNull(LocalServiceClaimGuard.analyze("服务没有启动，本地无法访问，需要重新排查。"))
        assertNull(LocalServiceClaimGuard.analyze("任务已启动，耗时 30 秒完成。"))
        assertNull(LocalServiceClaimGuard.analyze("之前已经启动成功，但切后台后退出了。"))
        assertNull(LocalServiceClaimGuard.analyze("PHP 网站启动失败：端口被占用。"))
        assertNull(LocalServiceClaimGuard.analyze("启动后可以通过 http://127.0.0.1:8080 访问页面。"))
        assertNull(
            LocalServiceClaimGuard.analyze(
                "提示默认未安装 python3/node/git/httpd，但实际列表里能看到它们，说明已就绪。",
            ),
        )
    }

    @Test
    fun `数据库或服务紧邻已就绪时仍触发真实探测`() {
        assertNotNull(LocalServiceClaimGuard.analyze("MariaDB 已就绪"))
        assertNotNull(LocalServiceClaimGuard.analyze("PHP 网站已就绪，可以访问"))
    }

    @Test
    fun `探测结果解析实测不可访问时判定失败`() {
        val claim = LocalServiceClaimGuard.analyze("PHP 网站已重启，监听 0.0.0.0:8080，首页 http://127.0.0.1:8080/ → 200")!!
        val output = """
            __WMB_SERVICE_PROBE__
            HTTP_PROC=MISSING
            HTTP_FAIL_0='http://127.0.0.1:8080/'
        """.trimIndent()
        val result = LocalServiceClaimGuard.parseProbeOutput(claim, output, 0)
        assertFalse(result.ok)
        assertTrue(result.detail.contains("失败"))
        assertTrue(result.detail.contains("未找到"))
        assertTrue(result.detail.contains("不可访问"))
    }

    @Test
    fun `探测请求真实成功后放行`() {
        val claim = LocalServiceClaimGuard.analyze(
            "MariaDB 保持运行，PHP 网站已重启，监听 0.0.0.0:8080，首页 http://127.0.0.1:8080/ → 200",
        )!!
        val output = """
            __WMB_SERVICE_PROBE__
            MARIADB_PROC=OK
            MARIADB_PING=OK
            HTTP_PROC=OK
            HTTP_OK_0='http://127.0.0.1:8080/'
        """.trimIndent()
        val result = LocalServiceClaimGuard.parseProbeOutput(claim, output, 0)
        assertTrue(result.detail, result.ok)
    }

    @Test
    fun `声称多个地址时任一地址失败都不放行且库不可用也失败`() {
        val claim = LocalServiceClaimGuard.analyze(
            "首页 http://127.0.0.1:8080/ 返回 200，接口 http://127.0.0.1:8080/api.php?action=prizes 返回 200；MariaDB 运行中",
        )!!
        assertEquals(2, claim.urls.size)
        val output = """
            __WMB_SERVICE_PROBE__
            MARIADB_PROC=MISSING
            MARIADB_PING=FAIL
            HTTP_PROC=OK
            HTTP_OK_0='http://127.0.0.1:8080/'
            HTTP_FAIL_1='http://127.0.0.1:8080/api.php?action=prizes'
        """.trimIndent()
        val result = LocalServiceClaimGuard.parseProbeOutput(claim, output, 0)
        assertFalse(result.ok)
        assertTrue(result.detail.contains("失败"))
    }

    @Test
    fun `配置清单与容器概况不会误触发服务探测`() {
        assertNull(
            LocalServiceClaimGuard.analyze(
                """
                本地容器配置：
                - 系统镜像：Alpine Linux 3.22（已安装 PHP 8.5、Nginx、MariaDB、PostgreSQL）
                - 任务已启动，工作区：本地私有
                - 端口映射：8080 -> 8080，访问地址 http://127.0.0.1:8080/
                - nginx 配置为监听端口 8080，配置状态：正常
                """.trimIndent(),
            ),
        )
        assertNull(
            LocalServiceClaimGuard.analyze(
                "容器已启动，内部已安装 MariaDB、PHP 与 Nginx，默认访问地址 http://127.0.0.1:8080/。",
            ),
        )
        assertNull(
            LocalServiceClaimGuard.analyze(
                "本地容器服务运行正常，内核 7.3.0，内存 1.8 GB 可用，数据盘已挂载。",
            ),
        )
    }

    @Test
    fun `代码块里的示例文本不作为回复成功断言`() {
        val reply = """
            下面是一段配置示例：
            ```ini
            ; MariaDB 已启动并监听 0.0.0.0:8080
            ; http://127.0.0.1:8080/ 返回 200
            ```
            以上只是配置文件内容，当前没有启动服务。
        """.trimIndent()
        assertNull(LocalServiceClaimGuard.analyze(reply))
    }

    @Test
    fun `按句匹配后只探测真正被声明的服务`() {
        val claim = LocalServiceClaimGuard.analyze("MariaDB 保持运行；PHP 网站尚未启动，稍后处理。")
        assertNotNull(claim)
        assertTrue(claim!!.checkMariadb)
        assertFalse(claim.checkHttp)
        assertTrue(claim.urls.isEmpty())

        val explicit = LocalServiceClaimGuard.analyze(
            "服务已启动，配置文件位于 /etc/nginx/nginx.conf，访问地址 http://127.0.0.1:8080/。",
        )
        assertNotNull(explicit)
        assertTrue(explicit!!.checkHttp)
        assertTrue(explicit.urls.any { it.contains("127.0.0.1:8080") })
        assertFalse(explicit.checkMariadb)
    }
}
