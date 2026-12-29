package com.wizard.wmb.linux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class MirrorDnsProvisionTest {

    private fun shSyntaxOk(script: String): Boolean {
        val probe = File.createTempFile("wmb-mirror-dns-", ".sh")
        return try {
            probe.writeText(script)
            val p = ProcessBuilder("/bin/sh", "-n", probe.absolutePath).redirectErrorStream(true).start()
            p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
        } finally {
            probe.delete()
        }
    }

    @Test
    fun guestDnsScript写入多nameserver兜底并配置重试轮换() {
        val script = MemoryDbProvision.guestDnsScript()
        assertTrue(script.contains("nameserver ${MemoryDbProvision.DNS_SLIRP}"))
        assertTrue(script.contains("nameserver ${MemoryDbProvision.DNS_FALLBACK_PRIMARY}"))
        assertTrue(script.contains("nameserver ${MemoryDbProvision.DNS_FALLBACK_SECONDARY}"))
        assertTrue(script.contains("options timeout:2 attempts:3 rotate"))
        assertTrue("DNS 脚本必须是合法 shell", shSyntaxOk(script))
    }

    @Test
    fun mirrorStillValid标记与源一致时复用() {
        val marker = "https://mirrors.aliyun.com/alpine v3.25"
        val repos = """
            https://mirrors.aliyun.com/alpine/v3.25/main
            https://mirrors.aliyun.com/alpine/v3.25/community
        """.trimIndent()
        assertTrue(MemoryDbProvision.mirrorStillValid(marker, repos))
    }

    @Test
    fun mirrorStillValid标记缺失或源为空时失效() {
        val repos = "https://mirrors.aliyun.com/alpine/v3.25/main"
        assertFalse(MemoryDbProvision.mirrorStillValid(null, repos))
        assertFalse(MemoryDbProvision.mirrorStillValid("", repos))
        assertFalse(MemoryDbProvision.mirrorStillValid("https://mirrors.aliyun.com/alpine v3.25", null))
        assertFalse(MemoryDbProvision.mirrorStillValid("https://mirrors.aliyun.com/alpine v3.25", ""))
        assertFalse(MemoryDbProvision.mirrorStillValid("  \n ", repos))
    }

    @Test
    fun mirrorStillValid源被重置回官方镜像时失效() {
        val marker = "https://mirrors.aliyun.com/alpine v3.25"
        val official = """
            https://dl-cdn.alpinelinux.org/alpine/v3.25/main
            https://dl-cdn.alpinelinux.org/alpine/v3.25/community
        """.trimIndent()
        assertFalse(MemoryDbProvision.mirrorStillValid(marker, official))
    }

    @Test
    fun mirrorStillValid源被改走其他镜像时失效() {
        val marker = "https://mirrors.cloud.tencent.com/alpine v3.25"
        val repos = """
            https://mirrors.aliyun.com/alpine/v3.25/main
            https://mirrors.aliyun.com/alpine/v3.25/community
        """.trimIndent()
        assertFalse(MemoryDbProvision.mirrorStillValid(marker, repos))
    }

    @Test
    fun mirrorStillValid注释行不计入源校验() {
        val marker = "https://mirrors.aliyun.com/alpine v3.25"
        val repos = """
            # previous mirror
            https://mirrors.aliyun.com/alpine/v3.25/main
            https://mirrors.aliyun.com/alpine/v3.25/community
        """.trimIndent()
        assertTrue(MemoryDbProvision.mirrorStillValid(marker, repos))
    }

    @Test
    fun mirrorScript校验既有标记且探测多镜像源() {
        val script = MemoryDbProvision.mirrorScript()
        // 标记与 repositories 仍匹配时直接复用，不重复探测
        assertTrue(script.contains("MARKER_BASE"))
        assertTrue(script.contains("grep -Fq"))
        // 保留多镜像探测顺序
        listOf(
            "https://mirrors.aliyun.com/alpine",
            "https://mirrors.cloud.tencent.com/alpine",
            "https://mirrors.tuna.tsinghua.edu.cn/alpine",
            "https://mirrors.ustc.edu.cn/alpine",
            "https://repo.huaweicloud.com/alpine",
        ).forEach { assertTrue(script.contains(it)) }
        // 成功后写 repositories 与标记
        assertTrue(script.contains("> /etc/apk/repositories"))
        assertTrue(script.contains(MemoryDbProvision.MIRROR_MARKER))
        assertTrue("镜像脚本必须是合法 shell", shSyntaxOk(script))
    }

    @Test
    fun officialRepositoriesScript清除镜像标记() {
        val script = MemoryDbProvision.officialRepositoriesScript()
        assertTrue(script.contains(MemoryDbProvision.OFFICIAL_REPOS))
        assertTrue(script.contains("rm -f ${MemoryDbProvision.MIRROR_MARKER}"))
    }
}
