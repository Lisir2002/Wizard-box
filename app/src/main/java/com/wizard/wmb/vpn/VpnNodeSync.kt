package com.wizard.wmb.vpn

import com.wizard.wmb.core.model.NodeInfo
import com.wizard.wmb.core.model.VpnStatus
import com.wizard.wmb.core.model.cleanNodeDisplayName

/**
 * VPN 已连接节点的一致性规则（纯 Kotlin，可在 JVM 单测中覆盖）。
 *
 * 约定：[VpnStatus.Connected.node] 是唯一真实节点来源。
 * 首页连接卡、节点列表高亮、延迟读数与通知栏都从它派生；
 * 连接自动选点、热切换成功、自检自动恢复成功时通过 [VpnNodeSession]
 * 把真实节点同步回偏好选中项与最近连接节点；切换失败不改任何偏好。
 */
internal object VpnNodeSync {

    /** 已连接时的真实节点名；未连接或为空返回 null */
    fun connectedNode(status: VpnStatus): String? =
        (status as? VpnStatus.Connected)?.node?.trim()?.takeIf { it.isNotEmpty() }

    /** 通知栏标题：与应用页使用同一套节点名清洗，不把推广尾巴带出去 */
    fun notificationTitle(node: String?): String {
        val cleaned = node?.let(::cleanNodeDisplayName).orEmpty()
        return if (cleaned.isEmpty()) "已连接" else "已连接 · $cleaned"
    }

    /**
     * 热切换目标判定：订阅里匹配到节点、探测可用、内核选点成功三者同时满足才返回节点；
     * 任一失败返回 null，调用方不得修改偏好与连接状态。
     */
    fun resolveSwitchTarget(
        requested: String?,
        matched: String?,
        probeOk: Boolean,
        selectOk: Boolean,
    ): String? {
        if (requested.isNullOrBlank() || matched.isNullOrBlank()) return null
        if (!probeOk || !selectOk) return null
        return matched
    }

    /** 首页/节点列表展示的节点：已连接时以真实节点为准，未连接才用用户偏好 */
    fun displayNode(nodes: List<NodeInfo>, status: VpnStatus, selected: String?): NodeInfo? {
        val live = connectedNode(status)
        if (live != null) {
            return nodes.firstOrNull { it.name == live }
                ?: nodes.firstOrNull { NodeGroupPlanner.normalize(it.name) == NodeGroupPlanner.normalize(live) }
        }
        return nodes.firstOrNull { it.name == selected }
    }

    /** 延迟读数与列表高亮使用的节点名：已连接时跟真实节点，未连接才用偏好 */
    fun displayNameKey(status: VpnStatus, selected: String?, display: NodeInfo?): String? =
        connectedNode(status)?.let { live -> display?.name ?: live } ?: selected

    /** 列表项是否处于当前激活（已连接）或偏好选中状态 */
    fun isActiveNode(node: NodeInfo, status: VpnStatus, selected: String?): Boolean {
        val live = connectedNode(status) ?: return node.name == selected
        return node.name == live || NodeGroupPlanner.normalize(node.name) == NodeGroupPlanner.normalize(live)
    }
}

/**
 * 连接节点会话：服务侧唯一写真实节点的入口。
 *
 * 自动选点、热切换成功、自检恢复成功都走 [applyConnected]，
 * 同时落 lastConnectedNode、偏好 markSelected 与 TunnelStateHolder 状态，
 * 避免三处各自更新造成分叉。
 */
internal class VpnNodeSession(
    private val markSelected: (String) -> Unit,
    private val applyStatus: (VpnStatus) -> Unit,
) {
    @Volatile
    var lastConnectedNode: String? = null
        private set

    /** 真实节点生效：同步偏好与状态，返回节点名；空白输入忽略并返回 null */
    fun applyConnected(node: String): String? {
        val clean = node.trim()
        if (clean.isEmpty()) return null
        lastConnectedNode = clean
        markSelected(clean)
        applyStatus(VpnStatus.Connected(clean))
        return clean
    }

    /**
     * 热切换结果落地：只有 [resolveSwitchTarget] 给出有效目标才同步，
     * 失败时保持原真实节点与偏好不变并返回 false。
     */
    fun applySwitch(
        requested: String?,
        matched: String?,
        probeOk: Boolean,
        selectOk: Boolean,
    ): String? = VpnNodeSync.resolveSwitchTarget(requested, matched, probeOk, selectOk)
        ?.let { applyConnected(it) }
}