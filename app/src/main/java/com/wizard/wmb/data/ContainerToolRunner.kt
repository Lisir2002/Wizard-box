package com.wizard.wmb.data

import com.wizard.wmb.core.agent.ContainerFiles
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.hostbridge.HostBridgeMediaCodec
import org.json.JSONArray
import com.wizard.wmb.core.agent.ToolProgressReporter
import com.wizard.wmb.core.agent.ToolProgressUpdate
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.linux.LinuxEnv
import com.wizard.wmb.linux.RunResult
import com.wizard.wmb.linux.WorkspaceContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

/**
 * 容器原生工具的统一执行器：通过 `/usr/local/bin/wmb-tool run <name>` 运行工具包入口。
 *
 * 约定：
 * - 参数 JSON 写到工作区私有临时文件后重定向进 stdin，工具名与临时路径才出现在命令行里；
 *   不把 Cookie、Token 或其它敏感环境变量拼进命令行。
 * - stdout / stderr / 退出码通过标记分段取回；output=text 直接作为结果，output=json 解析标准信封。
 * - 元数据与执行完全由 wmb-tool 与工具包自身决定，Kotlin 不再保留这批工具的业务实现。
 */
class ContainerToolRunner internal constructor(
    private val runCommand: suspend (command: String, timeoutMs: Long) -> RunResult,
    /** 以容器普通用户身份执行工具（不启用 fake root），供 PostgreSQL 等拒绝 root 的工具使用 */
    private val runUnprivilegedCommand: suspend (command: String, timeoutMs: Long) -> RunResult,
    /** 当前运行中的后台任务数，供 checkpoint restore 判断是否允许恢复；默认 0 */
    private val activeJobCount: () -> Int = { 0 },
    /**
     * 流式执行回调（生产环境接 LinuxEnv.runApk，复用 apk 互斥锁与镜像准备）；
     * 为空时声明进度模式的工具退回普通执行路径，仅不产生实时进度。
     */
    private val runApkStream: (suspend (command: String, timeoutMs: Long, onOutput: suspend (String) -> Unit) -> RunResult)? = null,
    /** 工具执行前回调（如启动宿主桥）；由调用方自行容错，失败不应阻断其他工具 */
    private val beforeExecute: suspend (ContainerToolDescriptor) -> Unit = {},
) : ContainerToolExecutor {

    /** 测试替身便捷构造：普通身份与普通用户身份共用同一执行器 */
    internal constructor(runCommand: suspend (command: String, timeoutMs: Long) -> RunResult) :
        this(runCommand, runCommand, { 0 }, null, {})

    constructor(
        linux: LinuxEnv,
        activeJobCount: () -> Int = { 0 },
        runApkStream: (suspend (command: String, timeoutMs: Long, onOutput: suspend (String) -> Unit) -> RunResult)? = null,
        beforeExecute: suspend (ContainerToolDescriptor) -> Unit = {},
    ) : this(
        runCommand = { command, timeoutMs -> linux.run(command, timeoutMs) },
        runUnprivilegedCommand = { command, timeoutMs -> linux.runUnprivileged(command, timeoutMs) },
        activeJobCount = activeJobCount,
        runApkStream = runApkStream,
        beforeExecute = beforeExecute,
    )

    /**
     * 读取容器工具目录：`wmb-tool list --json` 输出生效工具数组（工作区覆盖全局）。
     *
     * 56 个预置工具的完整 manifest JSON 约 80KB+，直接打到会话 stdout 会被 LinuxSession
     * 的 64K 字符捕获上限截断成半截 JSON。这里改为先落盘并编码为 base64 文件，
     * 再按小于捕获上限的切片多次取回，合并后一次性按 UTF-8 解码，避免截断与跨块乱码。
     */
    suspend fun list(): ContainerToolListResult {
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val dir = "$WORK_DIR/list-$token"
        val outB64 = "$dir/out.b64"
        try {
            val script = buildString {
                append("d=").append(ContainerFiles.quote(dir)).append("; mkdir -p ").append(ContainerFiles.quote(dir)).append("; ")
                append("$BIN list --json > ").append(ContainerFiles.quote("$dir/raw.json"))
                append(" 2> ").append(ContainerFiles.quote("$dir/err")).append("; code=$?; ")
                append("if [ \"\$code\" -eq 0 ]; then /bin/base64 ")
                    .append(ContainerFiles.quote("$dir/raw.json")).append(" | tr -d '\\n' > ").append(ContainerFiles.quote(outB64))
                    .append(" 2>> ").append(ContainerFiles.quote("$dir/err")).append("; code=$?; fi; ")
                append("size=\$(wc -c < ").append(ContainerFiles.quote(outB64)).append(" 2>/dev/null || echo 0); ")
                append("printf '__WMB_LIST_CODE__%s\\n__WMB_LIST_B64SIZE__%s\\n' \"\$code\" \"\$size\"; ")
                append("cat ").append(ContainerFiles.quote("$dir/err")).append(" 2>/dev/null")
            }
            val first = runCommand(script, 30_000L)
            val codeMatch = Regex("""__WMB_LIST_CODE__(\d+)""").find(first.output)
            val sizeMatch = Regex("""__WMB_LIST_B64SIZE__(\d+)""").find(first.output)
            val listCode = codeMatch?.groupValues?.get(1)?.toIntOrNull() ?: if (first.exitCode != 0) first.exitCode else -1
            if (listCode != 0) {
                val errPart = first.output.substringAfterLast("__WMB_LIST_B64SIZE__").lineSequence().drop(1).joinToString("\n").trim()
                val tail = errPart.ifBlank { first.output.trim() }.takeLast(300)
                return ContainerToolListResult(
                    output = tail.ifEmpty { "wmb-tool list --json 未返回目录内容" },
                    exitCode = if (first.exitCode != 0) first.exitCode else listCode,
                )
            }
            val b64Size = sizeMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val b64 = StringBuilder()
            var pos = 0
            while (pos < b64Size) {
                val expected = minOf(LIST_B64_SLICE_CHARS, b64Size - pos)
                val sliceCommand = buildString {
                    append("printf '__WMB_S_BEGIN__\\n'; ")
                    append("dd if=").append(ContainerFiles.quote(outB64))
                        .append(" bs=1 skip=").append(pos).append(" count=").append(expected).append(" 2>/dev/null; ")
                    append("printf '\\n__WMB_S_END__\\n'")
                }
                var clean = ""
                var sliceOk = false
                var lastSliceExit = 0
                var lastGotLength = 0
                // 每片最多取 2 次：用起止标记隔离会话启动/错误提示，并严格校验有效 base64 字符数
                repeat(2) {
                    if (!sliceOk) {
                        val slice = runCommand(sliceCommand, 20_000L)
                        lastSliceExit = slice.exitCode
                        if (slice.exitCode == 0) {
                            val begin = slice.output.lastIndexOf(SLICE_BEGIN_TAG)
                            val end = slice.output.lastIndexOf(SLICE_END_TAG)
                            if (begin >= 0 && end > begin + SLICE_BEGIN_TAG.length) {
                                val body = slice.output.substring(begin + SLICE_BEGIN_TAG.length, end)
                                val filtered = body.filter { isBase64Char(it) }
                                lastGotLength = filtered.length
                                if (filtered.length == expected) {
                                    clean = filtered
                                    sliceOk = true
                                }
                            }
                        }
                    }
                }
                if (!sliceOk) {
                    return ContainerToolListResult(
                        output = "读取工具目录分块失败（偏移 " + pos + "，期望 " + expected + " 字符，实际收到 " + lastGotLength + "，会话退出码 " + lastSliceExit + "）",
                        exitCode = if (lastSliceExit != 0) lastSliceExit else 1,
                    )
                }
                b64.append(clean)
                pos += expected
            }
            val decoded = runCatching { Base64.getDecoder().decode(b64.toString()) }.getOrElse { e ->
                return ContainerToolListResult(
                    output = "工具目录 base64 解码失败：" + (e.message ?: "非法编码"),
                    exitCode = 1,
                )
            }
            return ContainerToolListResult(output = String(decoded, Charsets.UTF_8), exitCode = 0)
        } finally {
            runCatching { runCommand("rm -rf " + ContainerFiles.quote(dir), 5_000L) }
        }
    }

    override suspend fun execute(tool: ContainerToolDescriptor, args: JSONObject): ToolOutcome {
        if (!NAME_RE.matches(tool.name)) {
            return ToolOutcome("容器工具名不合法：" + tool.name, true)
        }
        try {
            beforeExecute(tool)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // 执行前回调失败（例如宿主桥首次绑定失败）不影响当前工具及其他容器工具继续运行
        }
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val dir = WORK_DIR + "/invoke-" + token
        val argsPath = "$dir/args.json"
        val timeoutMs = tool.timeoutSec.coerceIn(1, 3600) * 1000L + 5_000L
        // 当前任务/工作区只作为非敏感环境变量传给工具包；缺失或空白时与宿主 currentTaskId/currentWorkspaceId 回退一致
        val workspace = currentCoroutineContext()[WorkspaceContext]
        val taskId = workspace?.taskId?.takeIf { it.isNotBlank() } ?: "default"
        val workspaceId = workspace?.workspaceId?.takeIf { it.isNotBlank() } ?: WorkspaceDefaults.DEFAULT_ID
        // 参数 JSON 先转 base64：写参命令与执行命令合并到同一个会话，避免每次工具调用串行开 4~5 个 proot 会话
        val argsB64 = Base64.getEncoder().encodeToString(args.toString().toByteArray(Charsets.UTF_8))
        val inlinePrep = tool.runAs != "unprivileged" && argsB64.length <= INLINE_ARGS_MAX_B64_CHARS
        val prepJoined = ContainerFiles.writeCommands(argsPath, args.toString(), append = false)
            .joinToString(" && ")
        var scriptFinishedCleanly = false
        try {
            if (!inlinePrep) {
                val prep = runCommand("$prepJoined && chmod 644 " + ContainerFiles.quote(argsPath), 30_000L)
                if (prep.exitCode != 0) {
                    return ToolOutcome(
                        "无法准备容器工具参数（" + tool.name + "）：" + prep.output.trim().takeLast(300),
                        true,
                    )
                }
            }
            // 执行 wmb-tool：stdin 来自参数文件，stdout/stderr 落盘后用标记分段输出；结尾在同一会话内清理临时目录
            val streaming = tool.progress && runApkStream != null
            val script = buildString {
                append("export WMB_TASK_ID=").append(ContainerFiles.quote(taskId)).append("; ")
                append("export WMB_WORKSPACE_ID=").append(ContainerFiles.quote(workspaceId)).append("; ")
                val activeJobs = activeJobCount().coerceAtLeast(0)
                append("export WMB_ACTIVE_JOBS=").append(ContainerFiles.quote(activeJobs.toString())).append("; ")
                if (streaming) append("export WMB_TOOL_PROGRESS_FD=3; ")
                append("d=").append(ContainerFiles.quote(dir)).append("; ")
                if (inlinePrep) append(prepJoined).append(" || exit 90; ")
                append("/usr/local/bin/wmb-tool run ").append(ContainerFiles.quote(tool.name))
                if (streaming) append(" 3>&1")
                append(" < ").append(ContainerFiles.quote(argsPath))
                append(" > ").append(ContainerFiles.quote("$dir/out"))
                append(" 2> ").append(ContainerFiles.quote("$dir/err"))
                append("; code=$?; ")
                append("printf '__WMB_EXIT__%s\\n' \"\$code\"; ")
                append("printf '__WMB_OUT__\\n'; ")
                append("cat ").append(ContainerFiles.quote("$dir/out")).append(" 2>/dev/null; ")
                append("printf '\\n__WMB_ERR__\\n'; ")
                append("cat ").append(ContainerFiles.quote("$dir/err")).append(" 2>/dev/null; ")
                append("rm -rf ").append(ContainerFiles.quote(dir)).append(" >/dev/null 2>&1")
            }
            val reporter = currentCoroutineContext()[ToolProgressReporter]
            val result = if (streaming) {
                val progressParser = ContainerProgressStreamParser()
                runApkStream(script, timeoutMs) { chunk ->
                    for (update in progressParser.feed(chunk)) {
                        reporter?.onProgress?.invoke(update)
                    }
                }
            } else if (tool.runAs == "unprivileged") {
                runUnprivilegedCommand(script, timeoutMs)
            } else {
                runCommand(script, timeoutMs)
            }
            scriptFinishedCleanly = result.exitCode == 0
            // 进度事件在会话流里先于 __WMB_EXIT__ 标记；正常路径的分段解析本来就会忽略它们，
            // 超时等无标记路径则剔除进度行，避免进度 JSON 混进错误信息。
            val rawForParse = if (streaming) stripProgressNoise(result.output) else result.output
            val parsed = parseEnvelopeOutput(rawForParse, result.exitCode)
            val outcome = buildOutcome(tool, parsed, result.exitCode)
            return outcome
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            return ToolOutcome("容器工具 " + tool.name + " 执行异常：" + (error.message ?: error.javaClass.simpleName), true)
        } finally {
            // 3) 正常路径脚本末尾已自清理；超时/中断/异常时兜底清理一次
            if (!scriptFinishedCleanly) {
                runCatching { runCommand("rm -rf " + ContainerFiles.quote(dir), 5_000L) }
            }
        }
    }

    companion object {
        private const val BIN = "/usr/local/bin/wmb-tool"
        private const val WORK_DIR = "/root/.cache/wizard-tools"
        private const val EXIT_PREFIX = "__WMB_EXIT__"
        /** 单次分块取回 base64 的字符数：须远小于 LinuxSession 64K 捕获上限 */
        private const val LIST_B64_SLICE_CHARS = 48_000
        private const val INLINE_ARGS_MAX_B64_CHARS = 96_000
        private const val SLICE_BEGIN_TAG = "__WMB_S_BEGIN__"
        private const val SLICE_END_TAG = "__WMB_S_END__"

        private fun isBase64Char(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '='

        private val NAME_RE = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

        /** 从分段输出中解析出退出码、stdout 与 stderr；超时或没有标记时 [ParsedOutput.interrupted] 为真 */
        internal data class ParsedOutput(
            val exitCode: Int,
            val stdout: String,
            val stderr: String,
            val interrupted: Boolean,
            val rawTail: String = "",
        )

        internal fun parseEnvelopeOutput(raw: String, runExitCode: Int): ParsedOutput {
            // 容器会话跑在 PTY 上，默认 ONLCR 会把 \n 转成 \r\n；先还原再按换行解析，
            // 避免把完整成功的 __WMB_EXIT__0 / __WMB_OUT__ / __WMB_ERR__ 误判为中断。
            val text = raw.replace("\r\n", "\n")
            val errMarker = "\n__WMB_ERR__\n"
            val errIndex = text.lastIndexOf(errMarker)
            val outMarker = "__WMB_OUT__\n"
            val outIndex = text.indexOf(outMarker)
            val exitCode = findExitCode(text.substring(0, if (outIndex >= 0) outIndex else text.length))
            if (errIndex < 0 || outIndex < 0 || outIndex > errIndex) {
                return ParsedOutput(
                    exitCode = if (exitCode >= 0) exitCode else runExitCode,
                    stdout = "",
                    stderr = if (errIndex >= 0) text.substring(errIndex + errMarker.length) else "",
                    interrupted = true,
                    rawTail = text.trim().takeLast(400),
                )
            }
            val stderr = text.substring(errIndex + errMarker.length)
            val stdout = text.substring(outIndex + outMarker.length, errIndex)
            return ParsedOutput(exitCode = exitCode, stdout = stdout, stderr = stderr, interrupted = false)
        }

        private fun findExitCode(prefix: String): Int {
            val line = prefix.lineSequence().map { it.trim() }.lastOrNull { it.startsWith(EXIT_PREFIX) }
                ?: return -1
            return line.removePrefix(EXIT_PREFIX).trim().toIntOrNull() ?: -1
        }

        internal fun buildOutcome(tool: ContainerToolDescriptor, parsed: ParsedOutput, runExitCode: Int): ToolOutcome {
            if (parsed.interrupted) {
                val reason = if (runExitCode < 0 || parsed.exitCode < 0) "超时或被中断" else "没有返回结果标记"
                val tail = parsed.rawTail.ifBlank { parsed.stderr }.trim().takeLast(300)
                return ToolOutcome(
                    "容器工具 " + tool.name + " 执行" + reason +
                        (if (tail.isNotEmpty()) "：$tail" else "；请检查工具是否卡住，或改用后台任务方式运行。"),
                    true,
                )
            }
            val exit = parsed.exitCode
            val stdout = parsed.stdout
            val stderr = parsed.stderr.trim()
            if (tool.output == "json") {
                val envelope = runCatching { JSONObject(stdout.trim()) }.getOrNull()
                if (envelope != null) {
                    val ok = envelope.optBoolean("ok", false)
                    val isError = envelope.optBoolean("isError", false) || !ok || exit != 0
                    val content = envelope.optString("output", "")
                    val artifact = envelope.optString("artifact", "")
                    val message = content.ifBlank {
                        if (isError) stderr.ifBlank { "容器工具 " + tool.name + " 执行失败（退出码 " + exit + "）" }
                        else "（没有输出）"
                    }
                    // media / visionRefused：严格校验，损坏的媒体字段失败关闭，不把坏数据送进多模态链路
                    val rawMedia = envelope.opt("media")
                    val media = if (rawMedia == null || rawMedia == JSONObject.NULL) {
                        emptyList()
                    } else {
                        val array = rawMedia as? JSONArray
                            ?: return ToolOutcome("容器工具 " + tool.name + " 返回的 media 字段无效：必须是数组。", true)
                        runCatching { HostBridgeMediaCodec.decodeArray(array) }.getOrElse { error ->
                            return ToolOutcome(
                                "容器工具 " + tool.name + " 返回的 media 字段无效：" + (error.message ?: "解析失败"),
                                true,
                            )
                        }
                    }
                    val rawVision = envelope.opt("visionRefused")
                    val visionRefused = if (rawVision == null || rawVision == JSONObject.NULL) {
                        false
                    } else {
                        rawVision as? Boolean
                            ?: return ToolOutcome("容器工具 " + tool.name + " 返回的 visionRefused 字段无效：必须是布尔值。", true)
                    }
                    return ToolOutcome(
                        output = message,
                        isError = isError,
                        media = media,
                        visionRefused = visionRefused,
                        artifact = artifact,
                    )
                }
                val fallback = listOf(stdout.trim(), stderr).filter { it.isNotEmpty() }.joinToString("\n")
                return ToolOutcome(
                    "容器工具 " + tool.name + " 的 output=json 信封无法解析" +
                        (if (exit != 0) "（退出码 " + exit + "）" else "") +
                        (if (fallback.isNotEmpty()) "：" + fallback.takeLast(400) else "。"),
                    true,
                )
            }
            val text = stdout.trimEnd('\n')
            if (exit == 0) {
                return ToolOutcome(text.ifBlank { "（没有输出）" })
            }
            val combined = buildList {
                if (text.isNotBlank()) add(text)
                if (stderr.isNotEmpty() && stderr != text.trim()) add(stderr)
            }.joinToString("\n").ifBlank {
                "容器工具 " + tool.name + " 执行失败（退出码 " + exit + "），没有输出。"
            }
            return ToolOutcome(combined, true)
        }
    }
}
/** 解析 wmb-tool 进度通道的一行 JSON：仅接受 {percent:int|null, text:string} 两个字段 */
internal fun parseProgressEventLine(rawLine: String): ToolProgressUpdate? {
    val line = rawLine.trim()
    if (!line.startsWith("{")) return null
    val obj = runCatching { JSONObject(line) }.getOrNull() ?: return null
    val keys = obj.keys().asSequence().toSet()
    if (keys != setOf("percent", "text")) return null
    val text = obj.opt("text") as? String ?: return null
    val percent: Int? = if (obj.isNull("percent")) {
        null
    } else {
        val number = obj.opt("percent") as? Number ?: return null
        number.toInt().coerceIn(0, 100)
    }
    return ToolProgressUpdate(percent = percent, text = text)
}

/**
 * 将流式会话输出中的进度行按行切出并转换为 ToolProgressUpdate。
 * 进入 __WMB_EXIT__ 标记后的 stdout/stderr 不再按进度解析，避免最终输出被误识别。
 */
internal class ContainerProgressStreamParser {
    private val buffer = StringBuilder()
    private var passedExit = false

    fun feed(chunk: String): List<ToolProgressUpdate> {
        if (chunk.isEmpty() || passedExit) return emptyList()
        buffer.append(chunk)
        val updates = mutableListOf<ToolProgressUpdate>()
        while (true) {
            val newline = buffer.indexOf("\n")
            if (newline < 0) break
            var end = newline
            if (end > 0 && buffer[end - 1] == '\r') end--
            val line = buffer.substring(0, end)
            buffer.delete(0, newline + 1)
            val trimmed = line.trim()
            if (trimmed.startsWith("__WMB_EXIT__")) {
                passedExit = true
                buffer.setLength(0)
                break
            }
            parseProgressEventLine(trimmed)?.let { updates += it }
        }
        return updates
    }
}

/** 超时等没有结果标记时，把会话流中的进度 JSON 行剔除，避免污染错误摘要 */
internal fun stripProgressNoise(raw: String): String {
    if (raw.replace("\r\n", "\n").contains("__WMB_OUT__\n")) return raw
    return raw.split('\n')
        .filterNot { parseProgressEventLine(it) != null }
        .joinToString("\n")
}
