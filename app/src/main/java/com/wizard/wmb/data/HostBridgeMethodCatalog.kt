package com.wizard.wmb.data

import com.wizard.wmb.core.agent.DocumentExtractView
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.multimodal.PixelRect
import com.wizard.wmb.core.agent.multimodal.SlicePlan
import com.wizard.wmb.core.agent.text.TextNormalizer
import com.wizard.wmb.core.agent.video.VideoFramePlan
import com.wizard.wmb.hostbridge.HostBridgeMethodSpec
import com.wizard.wmb.hostbridge.HostBridgeParams

/**
 * 宿主桥 v1 的宿主能力委托集合。
 *
 * 生产环境由 Repository 将 [AgentToolHost] 的收件箱/文档/媒体/后台任务能力注入；
 * 测试可注入同签名的测试替身，验证协议层参数解析、默认值与上下文传递。
 */
internal data class HostBridgeHostOps(
    val attachmentList: suspend () -> ToolOutcome,
    val attachmentInspect: suspend (id: String) -> ToolOutcome,
    val attachmentExtract: suspend (id: String) -> ToolOutcome,
    val attachmentRead: suspend (id: String, startLine: Int, endLine: Int) -> ToolOutcome,
    val attachmentImport: suspend (id: String, targetPath: String) -> ToolOutcome,
    val documentExtract: suspend (path: String, id: String, file: String, format: String, offset: Int, limit: Int) -> ToolOutcome,
    val imageSlice: suspend (id: String, region: PixelRect?, blockHeight: Int, overlapY: Int, cursor: Int, limit: Int) -> ToolOutcome,
    val videoFrames: suspend (id: String, intervalSeconds: Int, startSeconds: Int, endSeconds: Int, cursor: Int, limit: Int) -> ToolOutcome,
    val jobRun: suspend (action: String, command: String, id: String, offset: Long, lines: Int) -> ToolOutcome,
)

/**
 * 把宿主能力委托映射为宿主桥方法表（协议层统一做 token/版本/白名单/参数校验与响应编码）。
 * 方法名与 Python 预置包一一对应：attachment.* / document.extract / image.slice / video.frames / job.run。
 */
internal fun buildHostBridgeMethods(ops: HostBridgeHostOps): Map<String, HostBridgeMethodSpec> = mapOf(
    "attachment.list" to HostBridgeMethodSpec { _, _ -> ops.attachmentList() },
    "attachment.inspect" to HostBridgeMethodSpec(allowedParams = setOf("id")) { params, _ ->
        ops.attachmentInspect(HostBridgeParams.string(params, "id").trim())
    },
    "attachment.extract" to HostBridgeMethodSpec(allowedParams = setOf("id")) { params, _ ->
        ops.attachmentExtract(HostBridgeParams.string(params, "id").trim())
    },
    "attachment.read" to HostBridgeMethodSpec(
        allowedParams = setOf("id", "start_line", "end_line"),
    ) { params, _ ->
        ops.attachmentRead(
            HostBridgeParams.string(params, "id").trim(),
            HostBridgeParams.intOr(params, "start_line", 0),
            HostBridgeParams.intOr(params, "end_line", TextNormalizer.MAX_LINES),
        )
    },
    "attachment.import" to HostBridgeMethodSpec(allowedParams = setOf("id", "target")) { params, _ ->
        ops.attachmentImport(
            HostBridgeParams.string(params, "id").trim(),
            HostBridgeParams.string(params, "target").trim(),
        )
    },
    "document.extract" to HostBridgeMethodSpec(
        allowedParams = setOf("path", "id", "file", "format", "offset", "limit"),
    ) { params, _ ->
        ops.documentExtract(
            HostBridgeParams.string(params, "path").trim(),
            HostBridgeParams.string(params, "id").trim(),
            HostBridgeParams.string(params, "file").trim(),
            HostBridgeParams.string(params, "format").trim().ifEmpty { "auto" },
            HostBridgeParams.intOr(params, "offset", 1),
            HostBridgeParams.intOr(params, "limit", DocumentExtractView.DEFAULT_LINE_LIMIT),
        )
    },
    "image.slice" to HostBridgeMethodSpec(
        allowedParams = setOf("id", "region", "block_height", "overlap", "cursor", "limit"),
    ) { params, _ ->
        ops.imageSlice(
            HostBridgeParams.string(params, "id").trim(),
            HostBridgeParams.regionOrNull(params),
            HostBridgeParams.intOr(params, "block_height", SlicePlan.AUTO_BLOCK_HEIGHT),
            HostBridgeParams.intOr(params, "overlap", SlicePlan.DEFAULT_OVERLAP),
            HostBridgeParams.intOr(params, "cursor", 0),
            HostBridgeParams.intOr(params, "limit", 0),
        )
    },
    "video.frames" to HostBridgeMethodSpec(
        allowedParams = setOf("id", "interval_seconds", "start_seconds", "end_seconds", "cursor", "limit"),
    ) { params, _ ->
        ops.videoFrames(
            HostBridgeParams.string(params, "id").trim(),
            HostBridgeParams.intOr(params, "interval_seconds", VideoFramePlan.DEFAULT_INTERVAL_SECONDS),
            HostBridgeParams.intOr(params, "start_seconds", 0),
            HostBridgeParams.intOr(params, "end_seconds", 0),
            HostBridgeParams.intOr(params, "cursor", 0),
            HostBridgeParams.intOr(params, "limit", 0),
        )
    },
    "job.run" to HostBridgeMethodSpec(
        allowedParams = setOf("action", "command", "id", "offset", "lines"),
    ) { params, _ ->
        ops.jobRun(
            HostBridgeParams.string(params, "action").trim().lowercase(),
            HostBridgeParams.string(params, "command"),
            HostBridgeParams.string(params, "id").trim(),
            HostBridgeParams.longOr(params, "offset", -1L),
            HostBridgeParams.intOr(params, "lines", 120),
        )
    },
)