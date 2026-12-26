package com.wizard.wmb.core.agent

import com.wizard.wmb.core.agent.text.TextNormalizer
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.PixelRect
import com.wizard.wmb.core.agent.multimodal.SlicePlan
import com.wizard.wmb.core.agent.video.VideoFramePlan
import com.wizard.wmb.core.model.AiToolSpec
import com.wizard.wmb.core.model.ChatOpKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具执行的结果：输出文本、这次执行是不是失败了，以及需要直接送进多模态模型上下文的图片。
 *
 * [media] 只在当前回答的工具往返里随请求发送，不写入消息库；工具文本仍负责给出切片 id、坐标等可追溯信息。
 */
data class ToolOutcome(
    val output: String,
    val isError: Boolean = false,
    val media: List<EncodedMedia> = emptyList(),
    /**
     * 模型不支持多模态看图导致的拒绝：编排层据此直接向用户展示 [output] 并停止后续工具/请求，
     * 不改用 OCR 或其他降级路径。
     */
    val visionRefused: Boolean = false,
    /** 可选：结构化交互产物（如图表/几何/公式/校验卡片的 JSON 信封），仅用于界面展示，不进模型上下文。 */
    val artifact: String = "",
)

/**
 * 一个可被模型调用的工具。
 *
 * [needsApproval] 为真时，模型点了这个工具也要先问过用户；
 * 执行入口拿到的是已经解析好的参数对象。
 */
data class AgentTool(
    val spec: AiToolSpec,
    val kind: ChatOpKind = ChatOpKind.Tool,
    val needsApproval: Boolean = false,
    /** 按参数动态判断是否需要用户确认；为空时沿用 [needsApproval] */
    val approvalCheck: ((JSONObject) -> Boolean)? = null,
    /** 容器工具描述（tool.json）声明的状态变更标记；为空时由静态表兜底 */
    val stateChange: Boolean? = null,
    /** 工具自定义的审批说明与风险标签，供 code_describe / code_search 展示；为空时按默认规则推断 */
    val approvalSummary: String? = null,
    val riskSummary: String? = null,
    val run: suspend (JSONObject) -> ToolOutcome,
) {
    /** 这次调用是否需要先经过用户确认 */
    fun requiresApproval(args: JSONObject): Boolean = approvalCheck?.invoke(args) ?: needsApproval
}

/**
 * 工具执行需要的宿主能力。
 *
 * 抽成接口是为了让工具本身与「在哪执行」解耦：
 * 本地 Linux 环境、云端容器、测试替身都能提供同一组能力。
 */
interface ToolHost {
    /** 当前正在运行的后台任务数；由宿主注入容器工具（checkpoint restore 据此拒绝恢复），默认 0 */
    fun activeJobCount(): Int = 0

}

/**
 * 内置工具清单。
 *
 * 所有涉及容器资源的操作（文件、命令、网络请求、软件包、记忆库、网页搜索）
 * 都在本地 Linux 容器内执行，不落到应用宿主侧。
 * 跑命令、写文件、编辑/补丁修改、创建/复制/移动/删除路径、改权限、下载、发请求、安装软件包和破坏性记忆操作前必须让用户点头；
 * 查看工具列表、读取文件、列出目录、内容/文件名搜索、路径信息、搜索软件包、回忆记忆和网页搜索不改动状态，直接执行。
 */
object AgentTools {
    /**
     * 第十五阶段完成后，全部业务工具均已迁到容器预置包（wmb-tool + 宿主桥）；
     * 静态 Kotlin 注册表不再暴露任何模型可见工具，保留空清单以兼容既有调用点。
     */
    fun registry(host: ToolHost): List<AgentTool> = emptyList()
}
