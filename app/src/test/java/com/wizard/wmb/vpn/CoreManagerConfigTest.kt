package com.wizard.wmb.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreManagerConfigTest {

    @Test
    fun 运行配置补上受控DNS段并丢弃订阅里的DNS() {
        val input = """
            dns:
              enable: false
              nameserver:
                - 9.9.9.9
            proxies:
              - {name: a, type: trojan, server: example.com, port: 443}
            proxy-groups:
              - {name: Proxies, type: select, proxies: [a]}
            rules:
              - MATCH,Proxies
        """.trimIndent()
        val cleaned = SubscriptionSanitizer.sanitize(input)
        assertFalse("订阅自带的 DNS 段应被过滤", cleaned.contains("9.9.9.9"))

        val config = CoreManager.composeRuntimeConfig(cleaned, "secret")

        assertEquals(1, Regex("(?m)^dns:").findAll(config).count())
        assertTrue(config.contains("enable: true"))
        assertTrue(config.contains("enhanced-mode: fake-ip"))
        assertTrue(config.contains("proxy-server-nameserver:"))
        assertTrue(Regex("(?m)^external-controller: ").containsMatchIn(config))
        // 对齐 CMFA 架构：TUN 由原生 startTun 独立启动，运行配置里不再内嵌 tun 段
        assertFalse(config.contains("\ntun:"))
        assertFalse(config.contains("file-descriptor:"))
    }

    @Test
    fun GEOSITE规则分类名统一成随包数据的大写形式() {
        val yaml = """
            rules:
              - GEOSITE,youtube,YouTube
              - GEOSITE,cn@ads,DIRECT
              - DOMAIN-SUFFIX,google.com,Proxy
              - MATCH,Proxy
        """.trimIndent()
        val normalized = CoreManager.normalizeGeoSiteRules(yaml)
        assertTrue(normalized.contains("- GEOSITE,YOUTUBE,YouTube"))
        assertTrue(normalized.contains("- GEOSITE,CN@ads,DIRECT"))
        assertTrue(normalized.contains("- DOMAIN-SUFFIX,google.com,Proxy"))
    }

    @Test
    fun 从rules兜底规则取主分组() {
        val yaml = """
            rules:
              - DOMAIN-SUFFIX,google.com,节点选择
              - MATCH,节点选择 # 兜底
        """.trimIndent()
        assertEquals("节点选择", CoreManager.mainGroupFromYaml(yaml))
    }

    @Test
    fun 主分组名带引号与空格也能取出() {
        val yaml = """
            rules:
              - MATCH,'节点 选择'
        """.trimIndent()
        assertEquals("节点 选择", CoreManager.mainGroupFromYaml(yaml))
    }

    @Test
    fun 规则里没有MATCH时返回空() {
        val yaml = """
            rules:
              - DOMAIN-SUFFIX,google.com,DIRECT
        """.trimIndent()
        assertNull(CoreManager.mainGroupFromYaml(yaml))
        assertNull(CoreManager.mainGroupFromYaml("proxies: []"))
    }
}
