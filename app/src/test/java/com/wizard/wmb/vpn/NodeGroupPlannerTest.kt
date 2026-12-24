package com.wizard.wmb.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodeGroupPlannerTest {

    private val sample = """
        {"proxies":{
          "DIRECT":{"name":"DIRECT","type":"Direct"},
          "HK":{"name":"HK","type":"Vmess"},
          "SG":{"name":"SG","type":"Trojan"},
          "Proxies":{"name":"Proxies","type":"Selector","all":["HK","SG"],"now":"HK"},
          "自动选择":{"name":"自动选择","type":"URLTest","all":["HK","SG"]},
          "节点选择":{"name":"节点选择","type":"Selector","all":["自动选择","Proxies","DIRECT"],"now":"Proxies"},
          "手动":{"name":"手动","type":"Selector","all":["SG","HK"],"now":"SG"},
          "GLOBAL":{"name":"GLOBAL","type":"Selector","all":["DIRECT","节点选择"],"now":"DIRECT"}
        }}
    """.trimIndent()

    @Test
    fun 嵌套分组按外层到内层返回链路() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        val path = NodeGroupPlanner.plan(proxies, "节点选择", "SG")
        assertEquals(listOf("节点选择", "Proxies"), path)
    }

    @Test
    fun 主分组直接承载节点时只返回该分组() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        assertEquals(listOf("Proxies"), NodeGroupPlanner.plan(proxies, "Proxies", "HK"))
        assertEquals(listOf("手动"), NodeGroupPlanner.plan(proxies, "手动", "HK"))
    }

    @Test
    fun 主分组不存在或名字错误时回退到默认分组() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        assertEquals(listOf("Proxies"), NodeGroupPlanner.plan(proxies, null, "SG"))
        assertEquals(listOf("Proxies"), NodeGroupPlanner.plan(proxies, "旧分组名", "SG"))
    }

    @Test
    fun 节点不存在时返回空() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        assertNull(NodeGroupPlanner.plan(proxies, "节点选择", "不存在的节点"))
    }

    @Test
    fun 控制接口返回格式异常时解析为空() {
        assertNull(NodeGroupPlanner.parseProxies("not json"))
        assertNull(NodeGroupPlanner.parseProxies("{}"))
    }

    @Test
    fun 按指定分组找链路且不跨组() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        assertEquals(listOf("Proxies"), NodeGroupPlanner.planFrom(proxies, "Proxies", "SG"))
        assertEquals(listOf("节点选择", "Proxies"), NodeGroupPlanner.planFrom(proxies, "节点选择", "SG"))
        assertNull(NodeGroupPlanner.planFrom(proxies, "手动", "不存在"))
        assertNull(NodeGroupPlanner.planFrom(proxies, "自动选择", "SG"))
    }

    @Test
    fun 嵌套分组当前生效节点逐层跟随now() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        assertEquals("HK", NodeGroupPlanner.currentNode(proxies, "节点选择"))
        assertEquals("SG", NodeGroupPlanner.currentNode(proxies, "手动"))
        assertNull(NodeGroupPlanner.currentNode(proxies, "自动选择"))
    }

    @Test
    fun 指定节点优先且当前节点次之其余按分组顺序() {
        val proxies = NodeGroupPlanner.parseProxies(sample)!!
        assertEquals(listOf("SG", "HK"), NodeGroupPlanner.candidateOrder(proxies, "节点选择", "SG"))
        assertEquals(listOf("HK", "SG"), NodeGroupPlanner.candidateOrder(proxies, "节点选择", null))
        // 指定名字不存在时不能硬选，退回当前节点与其余节点
        assertEquals(listOf("HK", "SG"), NodeGroupPlanner.candidateOrder(proxies, "节点选择", "已下线"))
    }

    @Test
    fun 门户名称与订阅代理名不一致时按规范化名称匹配() {
        val yaml = """
            {"proxies":{
              "🇭🇰 香港 01":{"name":"🇭🇰 香港 01","type":"Vmess"},
              "剩余流量：10GB":{"name":"剩余流量：10GB","type":"Vmess"},
              "客服@mail.com":{"name":"客服@mail.com","type":"Vmess"},
              "节点选择":{"name":"节点选择","type":"Selector","all":["🇭🇰 香港 01","剩余流量：10GB","客服@mail.com"],"now":"🇭🇰 香港 01"}
            }}
        """.trimIndent()
        val proxies = NodeGroupPlanner.parseProxies(yaml)!!
        assertEquals("🇭🇰 香港 01", NodeGroupPlanner.matchNode(proxies, "香港 01"))
        assertEquals("🇭🇰 香港 01", NodeGroupPlanner.matchNode(proxies, "🇭🇰 香港 01"))
        assertNull(NodeGroupPlanner.matchNode(proxies, "剩余流量：10GB"))
        // 公告节点不进入候选
        assertEquals(listOf("🇭🇰 香港 01"), NodeGroupPlanner.candidateOrder(proxies, "节点选择", "香港 01"))
    }
}
