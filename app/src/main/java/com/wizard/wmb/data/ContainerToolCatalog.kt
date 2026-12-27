package com.wizard.wmb.data

import com.wizard.wmb.core.agent.AgentTool
import com.wizard.wmb.core.model.AiToolSpec
import com.wizard.wmb.core.agent.CodeModeRegistry
import com.wizard.wmb.core.agent.CodeToolMeta
import com.wizard.wmb.core.agent.DynamicToolSet
import com.wizard.wmb.core.agent.ToolOutcome
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** `wmb-tool list --json` 的原始执行结果（输出与退出码由执行器提供，便于单元测试替身） */
data class ContainerToolListResult(val output: String, val exitCode: Int)

/** 容器工具执行器抽象：生产实现为 [ContainerToolRunner]，单元测试可注入替身 */
fun interface ContainerToolExecutor {
    suspend fun execute(tool: ContainerToolDescriptor, args: JSONObject): ToolOutcome
}

/**
 * 一个容器原生工具（tool.json v1）的宿主侧描述。
 *
 * 元信息（标题、分组、关键词、审批规则、stateChange、参数 schema）全部来自工具包
 * 自带的 tool.json，宿主不再硬编码这些内容；Kotlin 只负责把它包装成 [AgentTool]。
 */
data class ContainerToolDescriptor(
    val name: String,
    val version: String,
    val scope: String,
    val path: String,
    val hash: String,
    val title: String,
    val description: String,
    val group: String,
    val keywords: List<String>,
    val aliases: List<String>,
    val notFor: List<String>,
    val runtime: String,
    val entry: String,
    val readOnly: Boolean,
    val stateChange: Boolean,
    val approvalMode: String,
    val approvalParam: String,
    val approvalValues: List<String>,
    val timeoutSec: Int,
    val parameters: JSONObject,
    val output: String,
    /** 执行身份：root（默认，proot fake root）或 unprivileged（普通用户，供 PostgreSQL 等拒绝 root 的程序使用） */
    val runAs: String = "root",
    /** 工具包是否通过进度通道实时上报进度（manifest progress=true） */
    val progress: Boolean = false,
) {
    /**
     * 包装成宿主统一的 [AgentTool]。
     *
     * @param trusted 是否属于 App 预置投放且未被改动的受信任工具；未受信任的工具
     *   无论 manifest 写的是什么审批规则，都至少触发一次宿主审批（用户选择信任后按工具规则）。
     */
    fun toAgentTool(executor: ContainerToolExecutor, trusted: Boolean): AgentTool {
        val actionValues = approvalValues.map { it.lowercase() }.toSet()
        val baseApprovalText = when (approvalMode) {
            "always" -> "每次调用都需要用户审批"
            "action" -> "按 " + approvalParam + " 判断（" + approvalValues.joinToString("、") + "）需要用户审批"
            else -> if (readOnly) "只读，无需审批" else "无需审批"
        }
        val approvalCheck: (JSONObject) -> Boolean = when (approvalMode) {
            "always" -> { _ -> true }
            "action" -> { args ->
                val value = args.optString(approvalParam).trim().lowercase()
                value.isNotEmpty() && value in actionValues
            }
            else -> { _ -> false }
        }
        val effectiveCheck: (JSONObject) -> Boolean = if (trusted) {
            approvalCheck
        } else {
            // 未受信任的工具（新安装、工作区覆盖或内容哈希变化）：首次调用一律走宿主审批
            { _ -> true }
        }
        val baseRisk = when (approvalMode) {
            "always" -> "需审批"
            "action" -> "按操作审批"
            else -> if (readOnly) "只读" else "无需审批"
        }
        val approvalSummary = if (trusted) baseApprovalText else {
            "新安装或已修改的容器工具，首次调用需要用户审批；用户选择信任后按工具规则（" + baseApprovalText + "）"
        }
        val riskSummary = if (trusted) baseRisk else "需审批（未受信任）"
        return AgentTool(
            spec = AiToolSpec(
                name = name,
                title = title,
                description = description,
                parameters = parameters,
            ),
            needsApproval = approvalMode == "always",
            approvalCheck = if (trusted && approvalMode == "never") null else effectiveCheck,
            stateChange = stateChange,
            approvalSummary = approvalSummary,
            riskSummary = riskSummary,
            run = { args -> executor.execute(this, args) },
        )
    }

    fun toMeta(): CodeToolMeta = CodeToolMeta(
        name = name,
        group = group.ifBlank { "其他" },
        summary = description.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(140),
        keywords = keywords,
        readOnly = readOnly,
        notFor = notFor,
        aliases = aliases,
    )
}

/**
 * 容器工具目录：读取 `wmb-tool list --json` 并转换为内存描述与 [AgentTool]。
 *
 * 容器不可用 / 未安装 / wmb-tool 退出非零时返回带明确原因的 [DynamicToolSet.error]，
 * 不抛异常、不崩溃；[CodeModeRegistry] 会保留上一次可用快照与静态宿主工具。
 */
class ContainerToolCatalog(
    private val listProvider: suspend () -> ContainerToolListResult,
    private val executor: ContainerToolExecutor,
    private val trustProvider: (ContainerToolDescriptor) -> Boolean = { false },
    /** 可选补充诊断（如容器 Python 3 安装失败原因），在读取失败时拼进错误说明 */
    private val diagnosticProvider: () -> String? = { null },
) {

    suspend fun load(): DynamicToolSet {
        val result = try {
            listProvider()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            return DynamicToolSet(error = "读取容器工具目录失败：" + (error.message ?: error.javaClass.simpleName))
        }
        if (result.exitCode != 0) {
            return DynamicToolSet(error = describeFailure(result))
        }
        val array = extractJsonArray(result.output)
            ?: return DynamicToolSet(
                error = "容器工具目录返回了无法解析的内容：" + result.output.trim().takeLast(160).ifBlank { "（空输出）" },
            )
        val tools = mutableListOf<AgentTool>()
        val metas = mutableMapOf<String, CodeToolMeta>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val descriptor = parseDescriptor(obj) ?: continue
            if (tools.any { it.spec.name == descriptor.name }) continue
            val trusted = runCatching { trustProvider(descriptor) }.getOrDefault(false)
            tools += descriptor.toAgentTool(executor, trusted)
            metas[descriptor.name] = descriptor.toMeta()
        }
        return DynamicToolSet(tools = tools, metas = metas)
    }

    private fun describeFailure(result: ContainerToolListResult): String {
        val tail = result.output.trim().takeLast(300)
        val hint = runCatching { diagnosticProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val lowered = result.output.lowercase()
        val base = when {
            result.exitCode == 127 || lowered.contains("wmb-tool: not found") || lowered.contains("not found") ->
                "容器工具运行时 wmb-tool 尚未就绪（可能容器 Python 3 缺失或环境尚未初始化）"
            lowered.contains("本地 linux 环境") || lowered.contains("尚未安装") || lowered.contains("还没装好") ->
                "容器环境尚未安装或未就绪"
            else -> "wmb-tool 读取工具目录失败（退出码 " + result.exitCode + "）"
        }
        return buildList {
            add(base)
            if (hint != null) add("原因：" + hint)
            if (tail.isNotEmpty()) add("输出：" + tail)
        }.joinToString("；").take(420)
    }

    companion object {
        /** 随 App 预置的第一批容器原生工具名：用于提示词能力判断与元信息兜底 */
        val PRELOAD_TOOL_NAMES: Set<String> = CodeModeRegistry.CONTAINER_TOOL_NAMES

        private val NAME_RE = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

        /**
         * 从命令输出中截取 JSON 数组（容忍 shell 登录提示等少量前后噪声）。
         *
         * 先整体解析；若输出前后混有带方括号的日志（如 `[INFO]`），再对候选 `[` 做
         * 字符串感知的括号配对，找到真正闭合且可解析为 JSON 数组的一段。
         */
        internal fun extractJsonArray(output: String): JSONArray? {
            // org.json 的 JSONArray 对未加引号的噪声（如 [INFO]...）容忍度很高，
            // 直接解析可能得到一个长度为 1 的伪数组；因此与括号配对候选统一比较元素个数
            var best: JSONArray? = runCatching { JSONArray(output.trim()) }.getOrNull()
            var scanned = 0
            var i = 0
            while (i < output.length && scanned < 64) {
                if (output[i] != '[') {
                    i++
                    continue
                }
                scanned++
                val end = findMatchingArrayEnd(output, i)
                if (end > i) {
                    val candidate = runCatching { JSONArray(output.substring(i, end + 1)) }.getOrNull()
                    if (candidate != null && (best == null || candidate.length() > best!!.length())) {
                        best = candidate
                    }
                }
                i++
            }
            return best
        }

        /** 返回从 [openIndex] 的 `[` 起与之配对的 `]` 下标（忽略字符串字面量内的括号与转义引号） */
        private fun findMatchingArrayEnd(text: String, openIndex: Int): Int {
            var depth = 0
            var inString = false
            var escaped = false
            for (idx in openIndex until text.length) {
                val ch = text[idx]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return idx
                    }
                }
            }
            return -1
        }

        /** 解析 `wmb-tool list --json` 的单项；字段不合法时返回 null（跳过坏条目，不让整个目录失效） */
        fun parseDescriptor(obj: JSONObject): ContainerToolDescriptor? = runCatching {
            val name = obj.optString("name").trim()
            if (!NAME_RE.matches(name)) return null
            val manifest = obj.optJSONObject("manifest") ?: return null
            if (manifest.optInt("schema", 0) != 1) return null
            val runtime = manifest.optString("runtime").trim()
            if (runtime != "sh" && runtime != "python3") return null
            val entry = manifest.optString("entry").trim()
            if (entry.isEmpty() || entry.startsWith("/") || entry.contains('\\') ||
                entry.split('/').any { it == ".." }
            ) {
                return null
            }
            val parameters = manifest.optJSONObject("parameters") ?: return null
            if (parameters.optString("type") != "object" || parameters.optJSONObject("properties") == null) return null
            val description = manifest.optString("description").trim()
            if (description.isEmpty()) return null
            val title = manifest.optString("title").trim().ifEmpty { name }
            val keywords = manifest.optJSONArray("keywords").stringList()
            val aliases = manifest.optJSONArray("aliases").stringList()
            val notFor = manifest.optJSONArray("notFor").stringList()
            val approvalRaw = manifest.opt("approval")
            var approvalMode = "never"
            var approvalParam = ""
            var approvalValues = emptyList<String>()
            when (approvalRaw) {
                is String -> if (approvalRaw in setOf("never", "always", "action")) approvalMode = approvalRaw
                is JSONObject -> {
                    approvalParam = approvalRaw.optString("param").trim()
                    approvalValues = approvalRaw.optJSONArray("values").stringList()
                    approvalMode = when (val mode = approvalRaw.optString("mode").trim().lowercase()) {
                        "never", "always" -> mode
                        "action" -> "action"
                        else -> if (approvalParam.isNotEmpty() && approvalValues.isNotEmpty()) "action" else "never"
                    }
                }
            }
            if (approvalMode == "action" && (approvalParam.isEmpty() || approvalValues.isEmpty())) {
                approvalMode = "always"
            }
            val timeoutSec = manifest.optInt("timeoutSec", 60).let { if (it in 1..3600) it else 60 }
            val output = manifest.optString("output", "text").let { if (it == "json") "json" else "text" }
            val runAs = manifest.optString("runAs", "root").trim().lowercase().let {
                if (it == "unprivileged") "unprivileged" else "root"
            }
            ContainerToolDescriptor(
                name = name,
                version = obj.optString("version").trim(),
                scope = obj.optString("scope").trim().ifEmpty { "global" },
                path = obj.optString("path").trim(),
                hash = obj.optString("hash").trim(),
                title = title,
                description = description,
                group = manifest.optString("group").trim().ifEmpty { "其他" },
                keywords = keywords,
                aliases = aliases,
                notFor = notFor,
                runtime = runtime,
                entry = entry,
                readOnly = manifest.optBoolean("readOnly", false),
                stateChange = manifest.optBoolean("stateChange", false),
                approvalMode = approvalMode,
                approvalParam = approvalParam,
                approvalValues = approvalValues,
                timeoutSec = timeoutSec,
                parameters = parameters,
                output = output,
                runAs = runAs,
                progress = manifest.optBoolean("progress", false),
            )
        }.getOrNull()

        private fun JSONArray?.stringList(): List<String> {
            if (this == null) return emptyList()
            val result = mutableListOf<String>()
            for (i in 0 until length()) {
                val value = optString(i).trim()
                if (value.isNotEmpty()) result += value
            }
            return result
        }
    }
}