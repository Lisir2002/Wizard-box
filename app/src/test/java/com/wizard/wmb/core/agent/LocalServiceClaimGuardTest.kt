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
    fun `含糊的成功结论不硬编码8080而是动态发现真实监听端口`() {
        val claim = LocalServiceClaimGuard.analyze("服务已重启完成，现在可以访问了")
        assertNotNull(claim)
        assertTrue(claim!!.checkHttp)
        assertTrue(claim.discoverHttp)
        assertTrue(claim.urls.isEmpty())
        val script = LocalServiceClaimGuard.buildProbeScript(claim)
        assertTrue(script.contains("discover_http"))
        assertTrue(script.contains("/proc/net/tcp"))
        val ok = LocalServiceClaimGuard.parseProbeOutput(
            claim,
            """
                __WMB_SERVICE_PROBE__
                HTTP_PROC=OK
                DYN_HTTP_FAIL=22
                DYN_HTTP_OK=80
            """.trimIndent(),
            0,
        )
        assertTrue(ok.detail, ok.ok)
        assertTrue(ok.detail.contains("80"))
        val fail = LocalServiceClaimGuard.parseProbeOutput(
            claim,
            """
                __WMB_SERVICE_PROBE__
                HTTP_PROC=OK
                DYN_HTTP_FAIL=22
            """.trimIndent(),
            0,
        )
        assertFalse(fail.ok)
        assertTrue(fail.detail.contains("http_discover=not_found"))
    }

    @Test
    fun `动态发现的探测脚本可被真实sh通过语法检查`() {
        val claim = LocalServiceClaimGuard.analyze("服务已重启完成，现在可以访问了")!!
        val file = java.io.File.createTempFile("wmb-probe-dyn", ".sh")
        try {
            file.writeText(LocalServiceClaimGuard.buildProbeScript(claim))
            val proc = ProcessBuilder("/bin/sh", "-n", file.absolutePath).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertTrue("探测脚本语法错误：" + out + "\n" + file.readText(), proc.waitFor() == 0)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `nginx监听80与无端口URL不会被误判为8080`() {
        val reply = """
            MariaDB / nginx / php-fpm85 均已启动，nginx 正常监听 0.0.0.0:80。
            VM 内访问 http://127.0.0.1/ 实测正常。
            VM 内 http://127.0.0.1/ 一切正常，手机访问地址是 http://127.0.0.1:8080/。
        """.trimIndent()
        val claim = LocalServiceClaimGuard.analyze(reply)!!
        assertTrue(claim.checkHttp)
        assertFalse(claim.discoverHttp)
        assertTrue(claim.urls.any { it == "http://127.0.0.1/" || it.startsWith("http://127.0.0.1:80") })
        assertTrue(claim.urls.any { it.contains(":8080") })
        val remapped = LocalServiceClaimGuard.remapMappedHostUrls(claim, mapOf(8080 to 80))
        assertEquals(listOf("http://127.0.0.1/", "http://127.0.0.1:80/"), remapped.urls.distinct())
        assertFalse(remapped.urls.any { it.contains(":8080") })
    }

    @Test
    fun `手机映射端口8080还原为VM80后探测通过`() {
        val claim = LocalServiceClaimGuard.analyze(
            "PHP 网站已启动，手机访问地址 http://127.0.0.1:8080/ 已可访问",
        )!!
        assertTrue(claim.urls.contains("http://127.0.0.1:8080/"))
        val remapped = LocalServiceClaimGuard.remapMappedHostUrls(claim, mapOf(8080 to 80))
        assertEquals(listOf("http://127.0.0.1:80/"), remapped.urls)
        val script = LocalServiceClaimGuard.buildProbeScript(remapped)
        assertTrue(script.contains("http://127.0.0.1:80/"))
        val ok = LocalServiceClaimGuard.parseProbeOutput(
            remapped,
            "__WMB_SERVICE_PROBE__\nHTTP_PROC=OK\nHTTP_OK_0='http://127.0.0.1:80/'",
            0,
        )
        assertTrue(ok.ok)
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
    fun `截图里的无工具验证结论会被识别为服务声明并抽取手机访问地址`() {
        val reply = """
            你好！我是 xing4.1-preview 模型。
            顺便说明一下：上一条消息里我没能看到图片内容（当时模型侧图像输入不可用），现在看来你已经切换到支持视觉的模型了，所以截图能正常读取了。😊
            博客服务一切正常，手机浏览器打开 http://127.0.0.1:41149/ 即可访问。有其他需要随时说。
        """.trimIndent()
        val claim = LocalServiceClaimGuard.analyze(reply)
        assertNotNull(claim)
        assertTrue(claim!!.checkHttp)
        assertTrue(claim.urls.contains("http://127.0.0.1:41149/"))
        assertTrue(claim.hostUrls.contains("http://127.0.0.1:41149/"))
        val remapped = LocalServiceClaimGuard.remapMappedHostUrls(claim, mapOf(41149 to 39100))
        assertEquals(listOf("http://127.0.0.1:39100/"), remapped.urls)
        assertEquals(listOf("http://127.0.0.1:41149/"), remapped.hostUrls)
    }

    @Test
    fun `明确标注仅虚拟机内访问的地址不作为手机宿主地址探测`() {
        val reply = "VM 内 http://127.0.0.1/ 一切正常，手机访问地址是 http://127.0.0.1:8080/。"
        val claim = LocalServiceClaimGuard.analyze(reply)!!
        assertTrue(claim.urls.contains("http://127.0.0.1/"))
        assertTrue(claim.urls.contains("http://127.0.0.1:8080/"))
        assertEquals(listOf("http://127.0.0.1:8080/"), claim.hostUrls)
    }

    @Test
    fun `服务正常与浏览器打开即可访问等结论都会触发探测且未来表述不会误触发`() {
        assertNotNull(LocalServiceClaimGuard.analyze("服务一切正常"))
        assertNotNull(LocalServiceClaimGuard.analyze("手机浏览器打开 http://127.0.0.1:41149/ 即可访问"))
        assertNull(LocalServiceClaimGuard.analyze("服务不正常，请检查日志"))
        assertNull(LocalServiceClaimGuard.analyze("重启后即可访问 http://127.0.0.1:8080/"))
        assertNull(LocalServiceClaimGuard.analyze("部署后服务一切正常"))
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
        assertTrue(result.detail.contains("=fail"))
        assertTrue(result.detail.contains("web_process=missing"))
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
        assertTrue(result.detail.contains("=fail"))
        assertTrue(result.detail.contains("mariadb_process=missing"))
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
    @Test
    fun `蓝牙无线调试VPN等设备状态结论不按本地Web服务探测`() {
        assertNull(LocalServiceClaimGuard.analyze("当前蓝牙状态：正常，蓝牙服务运行中，已开启。"))
        assertNull(LocalServiceClaimGuard.analyze("当前蓝牙状态：正常，已开启，服务运行中。"))
        assertNull(LocalServiceClaimGuard.analyze("蓝牙服务状态：正常，已连接设备 1 个。"))
        // 涉及 Web/数据库/端口或内核等易重叠描述时不能因设备词早退
        assertNotNull(LocalServiceClaimGuard.analyze("服务已启动，容器内核正常。"))
        assertNotNull(LocalServiceClaimGuard.analyze("Nginx 反向代理服务运行正常。"))
        assertNull(LocalServiceClaimGuard.analyze("Wi-Fi 服务运行正常，无线调试服务已启动。"))
        assertNull(LocalServiceClaimGuard.analyze("ADB 服务状态正常，设备控制服务运行中。"))
        assertNull(LocalServiceClaimGuard.analyze("VPN 服务运行中，代理隧道正常，节点已连接。"))
        // 带明确 Web 线索时仍按本地 Web 服务声明校验，不因出现设备词而放过
        assertNotNull(LocalServiceClaimGuard.analyze("VPN 服务正常，同时本地 PHP 网站已启动，访问 http://127.0.0.1:8080/ 即可。"))
        // 原有通用服务声明仍保持触发
        assertNotNull(LocalServiceClaimGuard.analyze("服务一切正常"))
        assertNotNull(LocalServiceClaimGuard.analyze("服务已重启完成，现在可以访问了"))
    }

    @Test
    fun `守卫兜底文案不直接暴露机器诊断行`() {
        val raw = "http_discover=not_found failed_ports=39100,5037\nweb_process=missing"
        val summary = LocalServiceClaimGuard.userSafeFailureSummary(raw)
        assertFalse(summary.contains("http_discover"))
        assertFalse(summary.contains("web_process"))
        assertFalse(summary.contains("failed_ports"))
        assertTrue(summary.contains("Web 服务"))
        val db = LocalServiceClaimGuard.userSafeFailureSummary("mariadb_process=missing mariadb_ping=fail\nweb_process=missing")
        assertTrue(db.contains("MariaDB"))
        assertFalse(db.contains("mariadb_process"))
    }
}
