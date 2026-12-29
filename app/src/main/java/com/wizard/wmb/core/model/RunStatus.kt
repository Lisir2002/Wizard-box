package com.wizard.wmb.core.model

/**
 * 工具/脚本执行的结构化运行状态，用于过程步骤与详情页的微渲染。
 *
 * 语义边界：
 * - [Success]：正常跑通；
 * - [ToolError]：工具链路本身不可用（权限、连接、环境缺失、协议/宿主异常）；
 * - [ScriptError]：工具正常执行，但脚本/命令逻辑出错（JS 语法/运行时错误、参数不合法、命令返回非零）；
 * - [Timeout]：达到时间上限终止，优先级高于底层原因；
 * - [Cancelled]：用户停止、拒绝或脚本被中止；
 * - [Unknown]：旧记录或没有结构化状态的结果，界面按中性处理，不靠文本猜测。
 */
enum class RunStatus(val wire: String) {
    Unknown("unknown"),
    Success("success"),
    ToolError("tool_error"),
    ScriptError("script_error"),
    Timeout("timeout"),
    Cancelled("cancelled");

    /** 是否为终止的失败状态（需要过程步骤展示错误色） */
    val isFailure: Boolean
        get() = this == ToolError || this == ScriptError || this == Timeout

    companion object {
        fun fromWire(raw: String?): RunStatus {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return Unknown
            return entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: Unknown
        }
    }
}
