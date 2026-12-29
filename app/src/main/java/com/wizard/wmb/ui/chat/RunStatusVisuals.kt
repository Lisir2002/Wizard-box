package com.wizard.wmb.ui.chat

import androidx.compose.ui.graphics.vector.ImageVector
import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.ui.icons.WizardIcons

/**
 * 步骤项的最终视觉状态：
 * - Done：旧记录缺省按成功处理；显式中止保持中性；
 * - Failed：旧记录缺省为 Unknown（中性），不靠文本猜成红/棕/紫；
 * - 执行中 / 等待确认尚未进入终态，由原来的进度与琥珀色表达。
 */
internal fun ChatOp.visualRunStatus(): RunStatus = when (state) {
    ChatOpState.Done -> when (runStatus) {
        RunStatus.Unknown -> RunStatus.Success
        RunStatus.Cancelled -> RunStatus.Cancelled
        else -> runStatus
    }

    ChatOpState.Failed -> when (runStatus) {
        RunStatus.Unknown -> RunStatus.Unknown
        RunStatus.Success -> RunStatus.ToolError
        else -> runStatus
    }

    else -> RunStatus.Unknown
}

/** 一组步骤的折叠摘要状态：取最严重的一档；仍在执行/等待时返回 null（由活动态表达） */
internal fun dominantRunStatus(ops: List<ChatOp>): RunStatus? {
    if (ops.isEmpty()) return null
    if (ops.any { it.state == ChatOpState.Running || it.state == ChatOpState.Generating || it.approval == ChatApproval.Pending }) {
        return null
    }
    val failed = ops.filter { it.state == ChatOpState.Failed }
    if (failed.isNotEmpty()) {
        val statuses = failed.map { it.visualRunStatus() }.toSet()
        return listOf(
            RunStatus.ToolError,
            RunStatus.ScriptError,
            RunStatus.Timeout,
            RunStatus.Cancelled,
            RunStatus.Unknown,
        ).firstOrNull { it in statuses } ?: RunStatus.Unknown
    }
    val statuses = ops.map { it.visualRunStatus() }.toSet()
    return when {
        RunStatus.Cancelled in statuses -> RunStatus.Cancelled
        RunStatus.Success in statuses -> RunStatus.Success
        else -> null
    }
}

internal fun runStatusIcon(status: RunStatus): ImageVector = when (status) {
    RunStatus.Success -> WizardIcons.check
    RunStatus.ToolError -> WizardIcons.warning
    RunStatus.ScriptError -> WizardIcons.code
    RunStatus.Timeout -> WizardIcons.clock
    RunStatus.Cancelled -> WizardIcons.stop
    RunStatus.Unknown -> WizardIcons.warning
}

internal fun runStatusLabel(status: RunStatus, doneAsCompleted: Boolean = false): String = when (status) {
    RunStatus.Success -> if (doneAsCompleted) "已完成" else "完成"
    RunStatus.ToolError -> "工具错误"
    RunStatus.ScriptError -> "脚本错误"
    RunStatus.Timeout -> "超时"
    RunStatus.Cancelled -> "已取消"
    RunStatus.Unknown -> "失败"
}

/** 过程/步骤/详情页里的主导失败状态（用于详情页和摘要，不含活动态检查） */
internal fun failureRunStatus(ops: List<ChatOp>): RunStatus? {
    val failed = ops.filter { it.state == ChatOpState.Failed }
    if (failed.isEmpty()) return null
    val statuses = failed.map { it.visualRunStatus() }.toSet()
    return listOf(
        RunStatus.ToolError,
        RunStatus.ScriptError,
        RunStatus.Timeout,
        RunStatus.Cancelled,
        RunStatus.Unknown,
    ).firstOrNull { it in statuses } ?: RunStatus.Unknown
}
