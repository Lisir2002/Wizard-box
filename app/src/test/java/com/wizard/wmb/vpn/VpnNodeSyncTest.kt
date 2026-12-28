package com.wizard.wmb.vpn

import com.wizard.wmb.core.model.NodeInfo
import com.wizard.wmb.core.model.VpnStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 已连接节点一致性单测：
 * - 连接自动选点 / 热切换成功同步 selected + lastConnectedNode + Connected.node；
 * - 热切换失败不改偏好、不改真实节点；
 * - 首页/列表按真实节点展示与高亮；
 * - 通知栏标题清洗掉门户推广尾巴，与应用页「地区+编号」一致。
 */
class VpnNodeSyncTest {

    private fun node(name: String, id: Long = 1L) = NodeInfo(
        id = id,
        type = "vmess",
        name = name,
        rate = "1",
        online = true,
    )

    @Test
    fun 自动选点后同步偏好与真实节点() {
        val selected = mutableListOf<String>()
        var status: VpnStatus = VpnStatus.Connecting
        val session = VpnNodeSession(
            markSelected = { selected += it },
            applyStatus = { status = it },
        )
        // 用户选的是香港01，探测后自动改连台湾01
        session.applyConnected("台湾01")
        assertEquals(listOf("台湾01"), selected)
        assertEquals("台湾01", session.lastConnectedNode)
        assertEquals(VpnStatus.Connected("台湾01"), status)
    }

    @Test
    fun 热切换成功同步偏好与真实节点() {
        val selected = mutableListOf<String>()
        var status: VpnStatus = VpnStatus.Connected("香港01")
        val session = VpnNodeSession(
            markSelected = { selected += it },
            applyStatus = { status = it },
        )
        val landed = session.applySwitch(
            requested = "日本01",
            matched = "日本01",
            probeOk = true,
            selectOk = true,
        )
        assertEquals("日本01", landed)
        assertEquals(listOf("日本01"), selected)
        assertEquals("日本01", session.lastConnectedNode)
        assertEquals(VpnStatus.Connected("日本01"), status)
    }

    @Test
    fun 热切换探测失败不污染偏好与真实节点() {
        val selected = mutableListOf<String>()
        var status: VpnStatus = VpnStatus.Connected("香港01")
        val session = VpnNodeSession(
            markSelected = { selected += it },
            applyStatus = { status = it },
        )
        val landed = session.applySwitch("日本01", "日本01", probeOk = false, selectOk = true)
        assertNull(landed)
        assertTrue(selected.isEmpty())
        assertNull(session.lastConnectedNode)
        assertEquals(VpnStatus.Connected("香港01"), status)
    }

    @Test
    fun 热切换选点失败或节点不存在不污染偏好() {
        assertNull(VpnNodeSync.resolveSwitchTarget("日本01", "日本01", probeOk = true, selectOk = false))
        assertNull(VpnNodeSync.resolveSwitchTarget("日本01", null, probeOk = true, selectOk = true))
        assertNull(VpnNodeSync.resolveSwitchTarget(null, "日本01", probeOk = true, selectOk = true))
    }

    @Test
    fun 通知栏标题清洗门户推广尾巴() {
        assertEquals(
            "已连接 · 日本01",
            VpnNodeSync.notificationTitle("🇯🇵 日本01 官网https://portal.example.com/sub?token=x"),
        )
        assertEquals("已连接 · 台湾01", VpnNodeSync.notificationTitle("台湾01"))
        assertEquals("已连接", VpnNodeSync.notificationTitle(null))
        assertEquals("已连接", VpnNodeSync.notificationTitle("   "))
    }

    @Test
    fun 已连接时展示与高亮以真实节点为准() {
        val nodes = listOf(node("香港01", 1), node("台湾01", 2), node("日本01", 3))
        val connected: VpnStatus = VpnStatus.Connected("台湾01")
        val display = VpnNodeSync.displayNode(nodes, connected, selected = "香港01")
        assertEquals("台湾01", display?.name)
        assertEquals("台湾01", VpnNodeSync.displayNameKey(connected, "香港01", display))
        assertTrue(VpnNodeSync.isActiveNode(nodes[1], connected, "香港01"))
        assertFalse(VpnNodeSync.isActiveNode(nodes[0], connected, "香港01"))

        val disconnected: VpnStatus = VpnStatus.Disconnected
        val idle = VpnNodeSync.displayNode(nodes, disconnected, selected = "香港01")
        assertEquals("香港01", idle?.name)
        assertEquals("香港01", VpnNodeSync.displayNameKey(disconnected, "香港01", idle))
        assertTrue(VpnNodeSync.isActiveNode(nodes[0], disconnected, "香港01"))
        assertFalse(VpnNodeSync.isActiveNode(nodes[1], disconnected, "香港01"))
    }
}