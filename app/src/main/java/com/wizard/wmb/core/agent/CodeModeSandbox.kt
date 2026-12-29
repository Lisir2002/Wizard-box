package com.wizard.wmb.core.agent

import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.model.RunStatus
import com.wizard.wmb.log.WizardLogger
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.JavaScriptException
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.RhinoException
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.WrapFactory
import org.mozilla.javascript.Wrapper
import java.util.concurrent.atomic.AtomicBoolean

private const val RUN_STATUS_ERROR_PROPERTY = "__wmbRunStatus"

/** 一次 Code Mode 脚本执行的结果 */
data class CodeExecutionResult(
    val output: String,
    val isError: Boolean = false,
    val toolCalls: Int = 0,
    val elapsedMs: Long = 0L,
    val state: CodeExecutionState = CodeExecutionState.COMPLETED,
    val evidence: CodeEvidencePack? = null,
    val warnings: List<String> = emptyList(),
    /** 脚本内工具调用返回的图片，随外层 code_execute 结果进入下一轮多模态请求 */
    val media: List<EncodedMedia> = emptyList(),
    /** 脚本内是否有图片工具因模型不支持多模态看图而拒绝执行 */
    val visionRefused: Boolean = false,
    /** 结构化运行状态：脚本语法/运行时错误、工具根因失败、超时或取消 */
    val runStatus: RunStatus = RunStatus.Unknown,
)

/**
 * Code Mode 的 JavaScript 沙箱。
 *
 * 模型写一段同步 JavaScript，脚本里只能通过注入的 `tools.<工具名>(参数对象)`
 * 或 `tools.call(名称, 参数对象)` 回到宿主调用注册表里的工具：
 * - 不暴露任何 Java 类与宿主对象，删除了 Packages / java / importPackage 等全局入口；
 * - 没有 require / import / fetch / XMLHttpRequest / 文件系统 API，网络只能走宿主工具；
 * - 工具调用失败以 JS Error 抛回脚本，可用 try/catch；
 * - 看门狗只做停滞与长计算采样，不设日常步数、调用次数或时长配额；
 *   仅内存即将崩溃、递归爆栈或外部取消时才紧急中止。
 *
 * 沙箱只负责语言层面的隔离与进展采样，工具审批与路径校验仍由宿主 Broker 在每次调用时执行。
 */
class CodeModeSandbox(
    private val stallMs: Long = 18_000L,
    private val longComputeMs: Long = 60_000L,
    private val graceMs: Long = 5_000L,
    private val outputCap: Int = 12_000,
    private val maxStackDepth: Int = 128,
) {

    /** 脚本内同步 sleep(毫秒) 的单次上限，防止一次等待拖满整个执行窗口 */
    private val maxSleepMs: Long = 30_000L

    fun execute(
        code: String,
        registry: CodeModeRegistry,
        tracker: CodeProgressTracker = CodeProgressTracker(stallMs, longComputeMs, graceMs),
        ledger: CodeStageLedger? = null,
        batchInvoke: ((List<Pair<String, JSONObject>>) -> List<ToolOutcome>)? = null,
        invoke: (String, JSONObject) -> ToolOutcome,
    ): CodeExecutionResult {
        val started = System.currentTimeMillis()
        val warnings = CodeModePolicy.staticHints(code).toMutableList()
        val collectedMedia = mutableListOf<EncodedMedia>()
        var visionRefused = false

        fun mediaSummary(): String = if (collectedMedia.isNotEmpty()) {
            "工具本轮返回 " + collectedMedia.size + " 张图片，已全部随本次结果附上多模态图像内容。"
        } else {
            ""
        }

        fun withMediaSummary(text: String): String {
            val summary = mediaSummary()
            return if (summary.isEmpty()) text else text + "\n" + summary
        }

        fun fail(
            message: String,
            calls: Int = 0,
            state: CodeExecutionState = CodeExecutionState.FAILED,
            runStatus: RunStatus = RunStatus.ScriptError,
        ) =
            CodeExecutionResult(
                output = if (warnings.isEmpty()) message else message + "\n【脚本静态提示】" + warnings.joinToString("；"),
                isError = true,
                toolCalls = calls,
                elapsedMs = System.currentTimeMillis() - started,
                state = state,
                warnings = warnings,
                visionRefused = visionRefused,
                runStatus = runStatus,
            )

        var normalized = normalizeCodeModeScript(code)
        if (normalized.isBlank()) {
            return fail("脚本为空：请在 code 参数里提供要执行的同步 JavaScript 代码。")
        }

        val codeOnly = CodeScriptSupport.codeOnlyView(normalized)
        val allToolNames = registry.names.toSet()
        val unknownDot = CodeScriptSupport.findUnknownDotTools(codeOnly, allToolNames)
        if (unknownDot.isNotEmpty()) {
            return fail(
                CodeScriptSupport.unknownToolsPreflightMessage(unknownDot, allToolNames),
                runStatus = RunStatus.ToolError,
            )
        }
        val unsupportedHint = CodeScriptSupport.preflightUnsupportedHint(codeOnly)
        if (unsupportedHint != null) {
            return fail("脚本未执行（本地预检拦截，未运行任何工具）：\n" + unsupportedHint)
        }

        val guard = SandboxGuard(tracker)
        SandboxContextFactory.setGuard(guard)
        val watchdog = startWatchdog(guard, tracker)
        val cx = SandboxContextFactory.enterContext()
        var toolCalls = 0
        try {
            cx.setLanguageVersion(Context.VERSION_ES6)
            cx.setClassShutter(ClassShutter { false })
            cx.setWrapFactory(SafeWrapFactory)
            val scope = cx.initStandardObjects()
            deleteJavaGlobals(scope)

            val argJsonFn = cx.evaluateString(
                scope,
                "(function(v){ return JSON.stringify(v === undefined || v === null ? {} : v); })",
                "prelude",
                1,
                null,
            ) as Function
            val displayFn = cx.evaluateString(
                scope,
                "(function(v){ if (v == null) return String(v); if (typeof v === 'string') return v; " +
                    "if (v instanceof String) return v.toString(); " +
                    "try { var s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); } })",
                "prelude",
                1,
                null,
            ) as Function

            fun toDisplay(cx: Context, scope: Scriptable, value: Any?): String =
                Context.toString(displayFn.call(cx, scope, scope, arrayOf(value)))

            fun toArgJson(cx: Context, scope: Scriptable, value: Any?): String {
                if (value == null || value is Undefined) return "{}"
                return Context.toString(argJsonFn.call(cx, scope, scope, arrayOf(value)))
            }

            fun throwScriptErrorAt(
                cx: Context,
                scope: Scriptable,
                message: String,
                lineNumber: Int,
                runStatus: RunStatus = RunStatus.ScriptError,
            ): Nothing {
                val err = cx.newObject(scope, "Error", arrayOf<Any?>(message))
                if (err is Scriptable) {
                    runCatching {
                        ScriptableObject.defineProperty(
                            err,
                            RUN_STATUS_ERROR_PROPERTY,
                            runStatus.wire,
                            ScriptableObject.DONTENUM,
                        )
                    }
                }
                throw JavaScriptException(err, "codemode.js", lineNumber)
            }

            fun throwScriptError(cx: Context, scope: Scriptable, message: String): Nothing {
                throwScriptErrorAt(cx, scope, message, 0)
            }

            /** 从参数对象里挑出可回显给模型的原始命令/路径类字符串参数（截断，避免超长） */
            fun rawArgPreview(args: JSONObject): String {
                val keys = listOf(
                    "command", "cmd", "script", "packages", "path", "url", "query",
                    "old_string", "new_string", "content", "name", "action", "group",
                )
                for (key in keys) {
                    val v = args.opt(key)
                    if (v is String && v.isNotBlank()) return key + "=" + v.take(200)
                }
                val first = args.keys().asSequence()
                    .map { it to args.opt(it) }
                    .firstOrNull { it.second is String && !(it.second as String).isBlank() }
                return first?.let { it.first + "=" + (it.second as String).take(200) } ?: ""
            }

            /** 判断失败是否像数据库/服务未启动类问题，以便给出与错误相关的专项建议 */
            fun looksLikeDbServiceFailure(outcome: ToolOutcome): Boolean {
                val text = outcome.output
                val markers = listOf(
                    "ERROR 2002", "Can't connect", "mariadb", "mysql", "mysqld",
                    "socket", "未监听", "服务未启动", "refused",
                )
                return markers.any { text.contains(it, ignoreCase = true) }
            }

            /** 在归一化脚本里定位本次工具调用所在行（1 起始）；优先按参数值匹配，再按工具名匹配 */
            fun locateCallLine(toolName: String, args: JSONObject): Int {
                val lines = normalized.split('\n')
                val argSample = args.keys().asSequence()
                    .map { args.opt(it) }.filterIsInstance<String>().firstOrNull { it.length >= 3 }
                val dotCall = Regex("""tools\s*\.\s*""" + Regex.escape(toolName) + """\s*\(""")
                val bareCall = Regex("""\b""" + Regex.escape(toolName) + """\s*\(""")
                fun matches(line: String) = dotCall.containsMatchIn(line) || bareCall.containsMatchIn(line)
                lines.forEachIndexed { index, line ->
                    if (matches(line) && (argSample == null || line.contains(argSample.take(40)))) return index + 1
                }
                lines.forEachIndexed { index, line -> if (matches(line)) return index + 1 }
                return 1
            }

            /** 工具失败抛错信息：真实输出（含退出码/stderr）在前，随后附位置、工具名、原始参数与可操作改写法 */
            fun failureMessage(name: String, outcome: ToolOutcome, args: JSONObject): String {
                val sb = StringBuilder()
                sb.append(outcome.output.ifBlank { "（工具无输出）" }.take(1_000))
                val userLine = locateCallLine(name, args)
                val codeLine = normalized.split('\n').getOrNull(userLine - 1)?.trim().orEmpty()
                sb.append("\n位置：第 ").append(userLine).append(" 行")
                if (codeLine.isNotBlank()) sb.append("：").append(codeLine.take(180))
                sb.append("\n工具：").append(name)
                val raw = rawArgPreview(args)
                if (raw.isNotBlank()) sb.append("\n原始调用参数：").append(raw)
                sb.append("\n修复建议：用 try/catch 或 tools.try(\"").append(name).append("\", {...}) 捕获本次失败，避免中断整段脚本；")
                sb.append("再检查命令与参数拼写、路径/端口是否正确；")
                if (looksLikeDbServiceFailure(outcome)) {
                    sb.append("若数据库服务未启动，请先调用 apk_tool(action=\"service\", packages=\"mariadb\") 拉起并通过健康检查后再重试；")
                }
                sb.append("不要原样反复重试同一条命令。")
                return sb.toString()
            }

            fun recordFreshOutcome(name: String, rawArgs: JSONObject, outcome: ToolOutcome): ToolOutcome {
                val images = outcome.media.filter { it.sendableAsImage }
                if (images.isNotEmpty()) {
                    collectedMedia += images
                }
                if (outcome.visionRefused) visionRefused = true
                ledger?.recordEntry(name, rawArgs, outcome, CodeModePolicy.isStateChange(name))
                tracker.recordCall(name, rawArgs, outcome, CodeModePolicy.isStateChange(name))
                guard.suspendedReason = tracker.reasonAt()
                return outcome
            }

            fun runTool(name: String, rawArgs: JSONObject): ToolOutcome {
                val replay = ledger?.replay(name, rawArgs)
                if (replay != null) return replay
                tracker.beginToolCall()
                val outcome = try {
                    invoke(name, rawArgs)
                } catch (error: Throwable) {
                    ToolOutcome("工具 " + name + " 调用异常：" + (error.message ?: "未知原因"), true, runStatus = RunStatus.ToolError)
                } finally {
                    tracker.endToolCall()
                }
                guard.suspendedReason = null
                return recordFreshOutcome(name, rawArgs, outcome)
            }

            /** 批量执行：先走账本回放，未命中的交宿主批量桥（只读并发/副作用串行），最后统一串行记账 */
            fun runToolsBatch(requests: List<Pair<String, JSONObject>>): List<ToolOutcome> {
                val results = arrayOfNulls<ToolOutcome>(requests.size)
                val pendingIndices = mutableListOf<Int>()
                val pendingCalls = mutableListOf<Pair<String, JSONObject>>()
                requests.forEachIndexed { index, (name, rawArgs) ->
                    val replay = ledger?.replay(name, rawArgs)
                    if (replay != null) {
                        results[index] = replay
                    } else {
                        pendingIndices.add(index)
                        pendingCalls.add(name to rawArgs)
                    }
                }
                val fresh = try {
                    tracker.beginToolCall()
                    if (pendingCalls.isEmpty()) {
                        emptyList()
                    } else if (batchInvoke != null) {
                        try {
                            batchInvoke.invoke(pendingCalls)
                        } catch (error: Throwable) {
                            pendingCalls.map { ToolOutcome("批量工具调用异常：" + (error.message ?: "未知原因"), true, runStatus = RunStatus.ToolError) }
                        }
                    } else {
                        pendingCalls.map { (name, rawArgs) ->
                            try {
                                invoke(name, rawArgs)
                            } catch (error: Throwable) {
                                ToolOutcome("工具 " + name + " 调用异常：" + (error.message ?: "未知原因"), true, runStatus = RunStatus.ToolError)
                            }
                        }
                    }
                } finally {
                    tracker.endToolCall()
                }
                pendingIndices.forEachIndexed { k, originalIndex ->
                    val (name, rawArgs) = requests[originalIndex]
                    val outcome = fresh.getOrNull(k)
                        ?: ToolOutcome("批量调用结果缺失（工具 " + name + "）", true, runStatus = RunStatus.ToolError)
                    results[originalIndex] = recordFreshOutcome(name, rawArgs, outcome)
                }
                return results.map { it ?: ToolOutcome("工具调用无返回", true) }
            }

            fun paramHint(name: String): String {
                val tool = registry.tool(name) ?: return ""
                val sig = CodeModeTools.parameterSignature(tool)
                return if (sig.isEmpty()) "" else "\n参数签名参考：" + sig.joinToString(", ")
            }

            /**
             * 参数签名只在确实是参数/用法类错误时附上：
             * 业务失败（写入任务清单失败、服务启动失败、记忆库退出码 -1 等）不再追加签名，避免误导模型反复改参数。
             */
            fun errorParamHint(name: String, outcome: ToolOutcome): String {
                val text = outcome.output.trimStart()
                if (text.startsWith("退出码 ") || text.startsWith("命令超时") || text.contains("ERROR 2002")) return ""
                val usageHints = listOf(
                    "参数", "缺少", "需要提供", "不合法", "只能是", "必填", "未知参数", "不能为空", "取值非法", "用法",
                )
                if (usageHints.none { text.contains(it) }) return ""
                if (text.contains("超时") || text.contains("退出码 ")) return ""
                return paramHint(name)
            }

            fun jsonToJs(cx: Context, scope: Scriptable, value: Any?): Any? = when (value) {
                null, JSONObject.NULL -> null
                is JSONObject -> {
                    val obj = cx.newObject(scope)
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        ScriptableObject.putProperty(obj, key, jsonToJs(cx, scope, value.opt(key)))
                    }
                    obj
                }
                is JSONArray -> {
                    val items = arrayOfNulls<Any?>(value.length())
                    for (i in items.indices) items[i] = jsonToJs(cx, scope, value.opt(i))
                    cx.newArray(scope, items)
                }
                is Boolean, is String -> value
                is Number -> value.toDouble()
                else -> value.toString()
            }

            /** 解析 artifact JSON 信封：data（结构化产物）/ summary / latex，与 tools.data 保持同一口径 */
            fun envelopeParts(outcome: ToolOutcome): Triple<Any?, String, String> {
                var dataValue: Any? = null
                var summary = ""
                var latex = ""
                if (outcome.artifact.isNotBlank()) {
                    val env = runCatching { JSONObject(outcome.artifact) }.getOrNull()
                    if (env != null) {
                        val d = env.opt("data")
                        if (d is JSONObject || d is JSONArray) {
                            dataValue = jsonToJs(cx, scope, d)
                        }
                        if (env.has("summary")) summary = env.optString("summary")
                        if (env.has("latex")) latex = env.optString("latex")
                    }
                }
                return Triple(dataValue, summary, latex)
            }

            /** 统一结构化视图：{ok, text, data, summary?, latex?, error?}，不抛异常，供 tools.data / try / batch 复用 */
            fun outcomeToJs(cx: Context, scope: Scriptable, outcome: ToolOutcome): Any? {
                val obj = cx.newObject(scope)
                ScriptableObject.putProperty(obj, "ok", !outcome.isError)
                ScriptableObject.putProperty(obj, "text", outcome.output)
                val (dataValue, summary, latex) = envelopeParts(outcome)
                ScriptableObject.putProperty(obj, "data", dataValue)
                if (summary.isNotBlank()) ScriptableObject.putProperty(obj, "summary", summary)
                if (latex.isNotBlank()) ScriptableObject.putProperty(obj, "latex", latex)
                if (outcome.isError) ScriptableObject.putProperty(obj, "error", outcome.output)
                return obj
            }

            /**
             * 直接调用（tools.xxx(...) / tools.call(...) / 裸工具名）的成功返回值：
             * 用 Rhino String 包装对象承载——既能按字符串使用（trim/length/indexOf/拼接/模板插值/String()），
             * 又可读 .ok / .text / .data / .summary / .latex / .error 属性。
             */
            fun outcomeWrapper(cx: Context, scope: Scriptable, outcome: ToolOutcome): Any? {
                val wrapper = cx.newObject(scope, "String", arrayOf<Any?>(outcome.output))
                ScriptableObject.putProperty(wrapper, "ok", !outcome.isError)
                ScriptableObject.putProperty(wrapper, "text", outcome.output)
                val (dataValue, summary, latex) = envelopeParts(outcome)
                ScriptableObject.putProperty(wrapper, "data", dataValue)
                if (summary.isNotBlank()) ScriptableObject.putProperty(wrapper, "summary", summary)
                if (latex.isNotBlank()) ScriptableObject.putProperty(wrapper, "latex", latex)
                if (outcome.isError) ScriptableObject.putProperty(wrapper, "error", outcome.output)
                return wrapper
            }

            /** 统一把 JS 参数转换为工具参数对象：支持工具主参数简写（如 tools.shell("ls")）和常见字段别名容错 */
            fun coerceToolArgs(toolName: String, value: Any?): JSONObject {
                val tool = registry.tool(toolName)
                val props = tool?.spec?.parameters?.optJSONObject("properties")
                val req = tool?.spec?.parameters?.optJSONArray("required")
                val obj = when {
                    value == null || value is Undefined -> JSONObject()
                    value is CharSequence || value is Number || value is Boolean -> {
                        val key = CodeScriptSupport.primaryStringParam(props, req)
                            ?: throwScriptError(cx, scope, "工具 " + toolName + " 需要参数对象 {...}，不能直接传字符串；请按工具参数名传键值。")
                        JSONObject().put(key, value.toString())
                    }
                    else -> JSONObject(toArgJson(cx, scope, value))
                }
                return CodeScriptSupport.applyArgAliases(props, obj)
            }

            val nativeInvoke = object : BaseFunction() {
                override fun call(
                    cx: Context,
                    scope: Scriptable,
                    thisObj: Scriptable?,
                    args: Array<out Any?>?,
                ): Any? {
                    val name = Context.toString(args?.getOrNull(0)).trim()
                    if (name.isEmpty()) throwScriptError(cx, scope, "工具名不能为空。")
                    if (registry.tool(name) == null) {
                        throwScriptErrorAt(
                            cx,
                            scope,
                            "没有名为 " + name + " 的工具；请先在宿主侧用 code_search 查找，并用 code_describe 查看参数。",
                            0,
                            RunStatus.ToolError,
                        )
                    }
                    toolCalls++
                    val rawArgs = Context.toString(args?.getOrNull(1)).ifBlank { "{}" }
                    val parsed = try {
                        JSONObject(rawArgs)
                    } catch (_: Throwable) {
                        null
                    } ?: throwScriptError(
                        cx,
                        scope,
                        "工具 " + name + " 的参数必须是一个对象，例如 tools." + name + "({...})。",
                    )
                    val outcome = runTool(name, parsed)
                    if (outcome.isError) {
                        // wrapped 脚本 = "(function(){\n" + normalized + "\n})()",归一化行号 +1 即 wrapped 行号
                        val wrappedLine = locateCallLine(name, parsed) + 1
                        val message = failureMessage(name, outcome, parsed) + errorParamHint(name, outcome)
                        throwScriptErrorAt(cx, scope, message, wrappedLine, outcome.effectiveRunStatus())
                    }
                    return outcomeWrapper(cx, scope, outcome)
                }
            }

            val toolsObj = cx.newObject(scope)
            registry.tools.forEach { tool ->
                val toolName = tool.spec.name
                val fn = object : BaseFunction() {
                    override fun call(
                        cx: Context,
                        scope: Scriptable,
                        thisObj: Scriptable?,
                        args: Array<out Any?>?,
                    ): Any? {
                        val jsonArgs = try {
                            coerceToolArgs(toolName, args?.getOrNull(0)).toString()
                        } catch (e: JavaScriptException) {
                            throw e
                        } catch (_: Throwable) {
                            throwScriptError(cx, scope, "工具 " + toolName + " 的参数必须是参数对象，例如 tools." + toolName + "({...})。")
                        }
                        return nativeInvoke.call(cx, scope, scope, arrayOf<Any?>(toolName, jsonArgs))
                    }
                }
                ScriptableObject.putProperty(toolsObj, toolName, fn)
                // 兼容直接写 工具名({...}) 而不带 tools. 前缀的常见写法（不覆盖 JS 内建全局）
                if (!ScriptableObject.hasProperty(scope, toolName)) {
                    ScriptableObject.putProperty(scope, toolName, fn)
                }
            }
            val genericCall = object : BaseFunction() {
                override fun call(
                    cx: Context,
                    scope: Scriptable,
                    thisObj: Scriptable?,
                    args: Array<out Any?>?,
                ): Any? {
                    val toolName = Context.toString(args?.getOrNull(0)).trim()
                    val jsonArgs = try {
                        coerceToolArgs(toolName, args?.getOrNull(1)).toString()
                    } catch (e: JavaScriptException) {
                        throw e
                    } catch (_: Throwable) {
                        throwScriptError(cx, scope, "工具 " + toolName + " 的参数必须是参数对象。")
                    }
                    return nativeInvoke.call(cx, scope, scope, arrayOf<Any?>(toolName, jsonArgs))
                }
            }
            ScriptableObject.putProperty(toolsObj, "call", genericCall)

            val dataFn = object : BaseFunction() {
                override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable?, args: Array<out Any?>?): Any? {
                    val name = Context.toString(args?.getOrNull(0)).trim()
                    if (name.isEmpty()) throwScriptError(cx, scope, "tools.data 的工具名不能为空。")
                    if (registry.tool(name) == null) throwScriptError(cx, scope, "没有名为 " + name + " 的工具。")
                    val parsed = try {
                        coerceToolArgs(name, args?.getOrNull(1))
                    } catch (e: JavaScriptException) {
                        throw e
                    } catch (_: Throwable) {
                        throwScriptError(cx, scope, "tools.data 的 args 参数格式错误，必须是参数对象。")
                    }
                    toolCalls++
                    val outcome = runTool(name, parsed)
                    if (outcome.isError) {
                        throwScriptErrorAt(
                            cx,
                            scope,
                            outcome.output.ifBlank { "工具 " + name + " 执行失败" } + errorParamHint(name, outcome),
                            0,
                            outcome.effectiveRunStatus(),
                        )
                    }
                    return outcomeToJs(cx, scope, outcome)
                }
            }
            ScriptableObject.putProperty(toolsObj, "data", dataFn)

            val tryFn = object : BaseFunction() {
                override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable?, args: Array<out Any?>?): Any? {
                    val first = args?.getOrNull(0)
                    // 支持 tools.try(() => tools.xxx({...})) 闭包写法：任何脚本语句抛错都收敛成 {ok:false, error, text}
                    if (first is Function) {
                        return try {
                            val v = first.call(cx, scope, scope, emptyArray<Any?>())
                            val text = if (v == null || v is Undefined) "" else toDisplay(cx, scope, v)
                            outcomeToJs(cx, scope, ToolOutcome(text, false))
                        } catch (e: CodeSuspended) {
                            throw e
                        } catch (e: JavaScriptException) {
                            val msg = runCatching { Context.toString(e.value) }.getOrNull().orEmpty()
                                .ifBlank { e.message.orEmpty() }.ifBlank { "执行失败" }
                            outcomeToJs(cx, scope, ToolOutcome(msg, true))
                        } catch (e: Throwable) {
                            outcomeToJs(cx, scope, ToolOutcome(e.message ?: "执行失败", true))
                        }
                    }
                    val name = Context.toString(first).trim()
                    if (name.isEmpty()) {
                        return outcomeToJs(cx, scope, ToolOutcome("tools.try 的工具名不能为空，或传一个函数 tools.try(() => tools.xxx(...))。", true))
                    }
                    if (registry.tool(name) == null) {
                        return outcomeToJs(cx, scope, ToolOutcome("没有名为 " + name + " 的工具，请先用 code_search 查工具名。", true))
                    }
                    val parsed = try {
                        coerceToolArgs(name, args?.getOrNull(1))
                    } catch (e: JavaScriptException) {
                        throw e
                    } catch (e: Throwable) {
                        return outcomeToJs(cx, scope, ToolOutcome("tools.try 的 args 参数格式错误，必须是参数对象。", true))
                    }
                    toolCalls++
                    return outcomeToJs(cx, scope, runTool(name, parsed))
                }
            }
            ScriptableObject.putProperty(toolsObj, "try", tryFn)

            val batchFn = object : BaseFunction() {
                override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable?, args: Array<out Any?>?): Any? {
                    val rawArray = args?.getOrNull(0)
                    if (rawArray !is NativeArray) {
                        throwScriptError(cx, scope, "tools.batch 的参数必须是数组：[{tool:\"工具名\", args:{...}}]。")
                    }
                    val length = rawArray.length.toInt()
                    if (length == 0) return cx.newArray(scope, emptyArray<Any?>())
                    if (length > 32) {
                        throwScriptError(cx, scope, "tools.batch 一次最多 32 个调用（当前 " + length + " 个），请分批执行。")
                    }
                    val requests = ArrayList<Pair<String, JSONObject>>(length)
                    for (i in 0 until length) {
                        val elem = rawArray.get(i)
                        if (elem !is Scriptable) {
                            throwScriptError(cx, scope, "tools.batch 第 " + (i + 1) + " 项不是对象，应为 {tool:\"工具名\", args:{...}}。")
                        }
                        val toolProp = ScriptableObject.getProperty(elem, "tool")
                        val altProp = ScriptableObject.getProperty(elem, "name")
                        val rawName = when {
                            toolProp != null && toolProp !is Undefined -> Context.toString(toolProp).trim()
                            altProp != null && altProp !is Undefined -> Context.toString(altProp).trim()
                            else -> ""
                        }
                        if (rawName.isEmpty()) {
                            throwScriptError(cx, scope, "tools.batch 第 " + (i + 1) + " 项缺少 tool 字段（工具名）。")
                        }
                        if (registry.tool(rawName) == null) {
                            // 未知工具放进结果数组作为失败项，而不是中断整批
                            requests.add(rawName to JSONObject().put("__batch_unknown_tool__", true))
                            continue
                        }
                        val parsed = try {
                            coerceToolArgs(rawName, ScriptableObject.getProperty(elem, "args"))
                        } catch (e: Throwable) {
                            if (e is CodeSuspended) throw e
                            throwScriptError(cx, scope, "tools.batch 第 " + (i + 1) + " 项 args 必须是参数对象。")
                        }
                        requests.add(rawName to parsed)
                    }
                    // 未知工具单独走错误项，其余走批量桥；保持输入顺序
                    val results = arrayOfNulls<Any?>(requests.size)
                    val validIndices = mutableListOf<Int>()
                    val validRequests = mutableListOf<Pair<String, JSONObject>>()
                    requests.forEachIndexed { i, (n, a) ->
                        if (a.optBoolean("__batch_unknown_tool__", false)) {
                            toolCalls++
                            results[i] = outcomeToJs(cx, scope, ToolOutcome("没有名为 " + n + " 的工具，请先用 code_search 查工具名。", true))
                        } else {
                            validIndices.add(i)
                            validRequests.add(n to a)
                        }
                    }
                    val outcomes = runToolsBatch(validRequests)
                    validIndices.forEachIndexed { k, originalIndex ->
                        toolCalls++
                        results[originalIndex] = outcomeToJs(cx, scope, outcomes[k])
                    }
                    return cx.newArray(scope, results)
                }
            }
            ScriptableObject.putProperty(toolsObj, "batch", batchFn)
            ScriptableObject.putProperty(scope, "tools", toolsObj)

            val consoleBuilder = StringBuilder()
            var consoleTruncated = false
            fun appendConsole(text: String) {
                tracker.recordOutput(text)
                if (consoleTruncated) return
                val cap = outputCap * 2
                if (consoleBuilder.length + text.length > cap) {
                    val room = (cap - consoleBuilder.length).coerceAtLeast(0)
                    if (room > 0) consoleBuilder.append(text.take(room))
                    consoleTruncated = true
                } else {
                    consoleBuilder.append(text)
                }
            }
            val consoleObj = cx.newObject(scope)
            val consoleFn = object : BaseFunction() {
                override fun call(
                    cx: Context,
                    scope: Scriptable,
                    thisObj: Scriptable?,
                    args: Array<out Any?>?,
                ): Any? {
                    if (args != null && args.isNotEmpty()) {
                        val line = args.joinToString(" ") { arg ->
                            if (arg == null || arg is Undefined) "undefined" else toDisplay(cx, scope, arg)
                        }
                        appendConsole(line + "\n")
                    } else {
                        appendConsole("\n")
                    }
                    return Undefined.instance
                }
            }
            listOf("log", "info", "warn", "error").forEach { name ->
                ScriptableObject.putProperty(consoleObj, name, consoleFn)
            }
            ScriptableObject.putProperty(scope, "console", consoleObj)

            // 同步等待助手：等后台服务起来时直接在脚本里 sleep(毫秒)，
            // 避免模型绕道用 Promise/setTimeout（沙箱不支持）或多花一轮 shell sleep。
            val sleepFn = object : BaseFunction() {
                override fun call(
                    cx: Context,
                    scope: Scriptable,
                    thisObj: Scriptable?,
                    args: Array<out Any?>?,
                ): Any? {
                    val requested = args?.firstOrNull()?.let { raw ->
                        runCatching { Context.toNumber(raw) }.getOrDefault(0.0)
                    } ?: 0.0
                    if (requested.isNaN() || requested <= 0.0) return Undefined.instance
                    val ms = requested.toLong().coerceAtMost(maxSleepMs)
                    tracker.beginToolCall()
                    try {
                        val deadline = System.currentTimeMillis() + ms
                        while (true) {
                            if (Thread.currentThread().isInterrupted) return Undefined.instance
                            val remaining = deadline - System.currentTimeMillis()
                            if (remaining <= 0L) break
                            try {
                                Thread.sleep(minOf(remaining, 200L))
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                    } finally {
                        tracker.endToolCall()
                    }
                    return Undefined.instance
                }
            }
            ScriptableObject.putProperty(scope, "sleep", sleepFn)
            // 模型习惯把沙箱助手也挂在 tools 下（tools.sleep(2000)），与全局 sleep(2000) 等价
            ScriptableObject.putProperty(toolsObj, "sleep", sleepFn)

            // 先编译再执行：语法错误尚未运行任何工具，安全地尝试修复常见模型笔误（缺失函数括号、对象属性缺逗号）
            var syntaxRepairAttempts = 0
            while (true) {
                val candidate = "(function(){\n" + normalized + "\n})()"
                try {
                    cx.compileString(candidate, "codemode.js", 1, null)
                    break
                } catch (error: RhinoException) {
                    val rawMessage = (error.message ?: error.details()).orEmpty().trim()
                    val repaired = if (syntaxRepairAttempts < 2) {
                        CodeScriptSupport.repairSyntaxError(normalized, rawMessage, (error.lineNumber() - 2).coerceAtLeast(0))
                    } else {
                        null
                    }
                    if (repaired != null && repaired != normalized) {
                        syntaxRepairAttempts++
                        WizardLogger.i("CodeModeSandbox", "已自动修复脚本语法：" + rawMessage.take(120))
                        warnings += "已自动修复常见脚本语法（" + rawMessage.substringBefore(" (codemode.js").take(80) + "），请核对修复处逻辑"
                        normalized = repaired
                        continue
                    }
                    WizardLogger.w(
                        "CodeModeSandbox",
                        "代码脚本语法错误：" + rawMessage.take(200) + " | " +
                            normalized.lineSequence().take(20).joinToString("\n").take(1200),
                    )
                    return fail(
                        CodeScriptSupport.formatFailureMessage(
                            rawMessage,
                            error.lineNumber(),
                            error.lineSource(),
                            normalized.split('\n'),
                        ),
                        toolCalls,
                    )
                }
            }

            val wrapped = "(function(){\n" + normalized + "\n})()"
            val result = cx.evaluateString(scope, wrapped, "codemode.js", 1, null)
            val returned = when {
                result == null || result is Undefined -> ""
                result is CharSequence -> result.toString()
                isNativeStringWrapper(result) -> result.toString()
                else -> runCatching { toDisplay(cx, scope, result) }.getOrDefault("")
            }
            val consoleText = consoleBuilder.toString().trimEnd('\n')
            val combinedBase = buildString {
                if (consoleText.isNotEmpty()) append(consoleText)
                if (returned.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(returned)
                }
            }
            val combined = if (warnings.isEmpty()) combinedBase else combinedBase + "\n【脚本静态提示】" + warnings.joinToString("；")
            val elapsed = System.currentTimeMillis() - started
            if (combined.isBlank()) {
                return CodeExecutionResult(
                    withMediaSummary("（脚本执行完成，没有输出。需要结果时请用 return 返回，或在脚本里 console.log 需要的摘要。）"),
                    false,
                    toolCalls,
                    elapsed,
                    warnings = warnings,
                    media = collectedMedia.toList(),
                    visionRefused = visionRefused,
                    runStatus = RunStatus.Success,
                )
            }
            val limited = if (combined.length > outputCap) {
                val headLen = (outputCap * 2) / 3
                val tailLen = (outputCap - headLen) / 2
                combined.take(headLen) +
                    "\n…（脚本输出过长已省略中段，原长 " + combined.length + " 字符，显示头 " + headLen +
                    " + 尾 " + tailLen + " 字符；请在脚本里只 return 汇总结论或关键字段）\n" +
                    combined.takeLast(tailLen)
            } else {
                combined
            }
            return CodeExecutionResult(
                withMediaSummary(limited),
                false,
                toolCalls,
                elapsed,
                warnings = warnings,
                media = collectedMedia.toList(),
                visionRefused = visionRefused,
                runStatus = RunStatus.Success,
            )
        } catch (suspended: CodeSuspended) {
            val reason = suspended.reason
            val message = when (reason) {
                CodeProgressReason.STALL -> "脚本长时间没有有效进展，已挂起等待决策。"
                CodeProgressReason.LONG_COMPUTE -> "脚本在做长时间本地计算，已挂起等待决策。"
                CodeProgressReason.ABORTED -> "脚本执行已取消。"
                CodeProgressReason.RESOURCE_CRASH -> "内存或栈空间不足，已紧急中止。"
            }
            val evidence = tracker.evidence(reason, code, message)
            val state = when (reason) {
                CodeProgressReason.ABORTED -> CodeExecutionState.ABORTED
                CodeProgressReason.RESOURCE_CRASH -> CodeExecutionState.RESOURCE_CRASH
                else -> CodeExecutionState.SUSPENDED
            }
            return CodeExecutionResult(
                output = message,
                isError = state != CodeExecutionState.SUSPENDED,
                toolCalls = toolCalls,
                elapsedMs = System.currentTimeMillis() - started,
                state = state,
                evidence = evidence,
                warnings = warnings,
                visionRefused = visionRefused,
                runStatus = when (state) {
                    CodeExecutionState.ABORTED -> RunStatus.Cancelled
                    CodeExecutionState.RESOURCE_CRASH -> RunStatus.ScriptError
                    else -> RunStatus.Unknown
                },
            )
        } catch (error: StackOverflowError) {
            tracker.recordCall("__emergency_stack__", JSONObject(), ToolOutcome("递归爆栈", true), false)
            val evidence = tracker.evidence(CodeProgressReason.RESOURCE_CRASH, code, "递归栈深度超限，已紧急中止。")
            return fail("递归栈深度超限，已紧急中止；请缩小递归规模或改为迭代。", toolCalls, CodeExecutionState.RESOURCE_CRASH)
                .copy(evidence = evidence)
        } catch (error: OutOfMemoryError) {
            val evidence = tracker.evidence(CodeProgressReason.RESOURCE_CRASH, code, "内存不足，已紧急中止。")
            return fail("内存不足，已紧急中止；请缩小处理范围或拆分脚本。", toolCalls, CodeExecutionState.RESOURCE_CRASH)
                .copy(evidence = evidence)
        } catch (error: Throwable) {
            val rootStatus = runStatusFromThrowable(error) ?: RunStatus.ScriptError
            return fail(formatFailure(error, normalized), toolCalls, runStatus = rootStatus)
        } finally {
            watchdog.stop()
            SandboxContextFactory.setGuard(null)
            Context.exit()
        }
    }

    private fun startWatchdog(guard: SandboxGuard, tracker: CodeProgressTracker): Watchdog {
        val stopped = AtomicBoolean(false)
        val thread = Thread {
            while (!stopped.get()) {
                runCatching {
                    tracker.reasonAt()?.let { guard.suspendedReason = it }
                }
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            }
        }.apply {
            isDaemon = true
            name = "code-mode-watchdog"
        }
        thread.start()
        return Watchdog(stopped, thread)
    }

    /** 从宿主工具失败抛出的 JS Error 上读取根因状态；普通脚本异常返回 null（按脚本错误处理） */
    private fun runStatusFromThrowable(error: Throwable): RunStatus? {
        val value = (error as? JavaScriptException)?.value ?: return null
        if (value !is Scriptable) return null
        val raw = runCatching { ScriptableObject.getProperty(value, RUN_STATUS_ERROR_PROPERTY) }.getOrNull() ?: return null
        if (raw === Scriptable.NOT_FOUND || raw is Undefined) return null
        val status = RunStatus.fromWire(raw.toString())
        return status.takeIf { it != RunStatus.Unknown }
    }

    private fun formatFailure(error: Throwable, normalizedCode: String): String {
        val lines = normalizedCode.split('\n')
        if (error is JavaScriptException) {
            val message = runCatching { Context.toString(error.value) }.getOrNull().orEmpty()
                .ifBlank { error.message.orEmpty() }
                .ifBlank { "未知错误" }
            return CodeScriptSupport.formatFailureMessage(message, error.lineNumber(), error.lineSource(), lines)
        }
        if (error is RhinoException) {
            val message = (error.message ?: error.details()).orEmpty().trim()
            return CodeScriptSupport.formatFailureMessage(message, error.lineNumber(), error.lineSource(), lines)
        }
        return "脚本执行失败：" + (error.message ?: error.javaClass.simpleName).take(1_200)
    }

    /** Rhino 的 JS String 包装对象（NativeString 为包内可见类，按类名识别），需要按其原始字符串取值 */
    private fun isNativeStringWrapper(value: Any?): Boolean =
        value is Scriptable && value.javaClass.name == "org.mozilla.javascript.NativeString"

    private fun deleteJavaGlobals(scope: Scriptable) {
        listOf(
            "Packages", "java", "javax", "org", "com", "net", "edu",
            "JavaAdapter", "importPackage", "importClass", "load", "loadClass",
            "defineClass", "print", "readFile", "readFully", "quit", "gc",
            "spawn", "sync", "version", "help",
        ).forEach { name -> ScriptableObject.deleteProperty(scope, name) }
    }

    private class SandboxGuard(val tracker: CodeProgressTracker) {
        @Volatile var suspendedReason: CodeProgressReason? = null
    }

    private class Watchdog(
        private val stopped: AtomicBoolean,
        private val thread: Thread,
    ) {
        fun stop() {
            stopped.set(true)
            runCatching { thread.join(500) }
        }
    }

    private object SandboxContextFactory : ContextFactory() {
        private val guards = ThreadLocal<SandboxGuard?>()

        fun setGuard(guard: SandboxGuard?) {
            guards.set(guard)
        }

        override fun makeContext(): Context {
            val cx = super.makeContext()
            cx.setOptimizationLevel(-1)
            cx.setInstructionObserverThreshold(10_000)
            cx.setMaximumInterpreterStackDepth(128)
            return cx
        }

        override fun hasFeature(cx: Context, featureIndex: Int): Boolean =
            if (featureIndex == Context.FEATURE_ENHANCED_JAVA_ACCESS) false else super.hasFeature(cx, featureIndex)

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val guard = guards.get() ?: return
            if (Thread.currentThread().isInterrupted) {
                throw CodeSuspended(CodeProgressReason.ABORTED)
            }
            val reason = guard.tracker.reasonAt()
            if (reason == null) {
                guard.suspendedReason = null
                return
            }
            throw CodeSuspended(reason)
        }
    }

    private class CodeSuspended(val reason: CodeProgressReason) : RuntimeException(reason.label)

    /** 不允许脚本拿到任何 Java 对象引用；基本类型与 JS 原生对象保持原样 */
    private object SafeWrapFactory : WrapFactory() {
        override fun wrap(cx: Context?, scope: Scriptable?, obj: Any?, staticType: Class<*>?): Any? {
            return when (obj) {
                null -> null
                is String, is Number, is Boolean -> obj
                is Scriptable -> obj
                is Wrapper -> wrap(cx, scope, obj.unwrap(), staticType)
                else -> null
            }
        }
    }

    private companion object {
        const val WATCHDOG_INTERVAL_MS = 200L
    }
}

/**
 * 把模型生成的代码整理成可执行的同步脚本体：
 * - 去掉 Markdown 代码围栏；
 * - 如果外层包裹了 `async () => { ... }` / `async function(){...}` / `(function(){...})()`
 *   等形式，只保留函数体（本沙箱是同步执行，不支持 async/await）；
 * - 去掉字符串与注释之外的 `await` 关键字。
 */
internal fun normalizeCodeModeScript(raw: String): String {
    var code = raw.trim()
    if (code.startsWith("```")) {
        val firstLineEnd = code.indexOf('\n')
        if (firstLineEnd >= 0) code = code.substring(firstLineEnd + 1)
        code = code.trimEnd()
        if (code.endsWith("```")) code = code.removeSuffix("```").trimEnd()
    }
    code = stripFunctionWrapper(code)
    code = stripAwaitKeyword(code)
    return CodeScriptSupport.normalizePunctuationOutsideStrings(code.trim())
}

/**
 * 仅剥离匿名函数/箭头函数外壳（例如模型只写了 `async () => { ... }` 没调用）。
 * 具名 `function main() { ... }` 声明必须原样保留：旧实现会把任意以 function 开头的
 * 脚本都当成外层包装，并用 lastIndexOf('}') 找结尾，导致「函数声明 + 后续工具调用」
 * 的合法脚本在最后一个对象字面量处被截断，产生难以理解的 SyntaxError。
 */
private fun stripFunctionWrapper(raw: String): String {
    val code = raw.trim()
    val patterns = listOf(
        Regex("^\\(?\\s*async\\s*\\([^)]*\\)\\s*=>\\s*\\{"),
        Regex("^\\(?\\s*async\\s+[A-Za-z_$][A-Za-z0-9_$]*\\s*=>\\s*\\{"),
        Regex("^\\(?\\s*\\([^)]*\\)\\s*=>\\s*\\{"),
        Regex("^\\(?\\s*(?:async\\s+)?function\\s*\\([^)]*\\)\\s*\\{"),
        Regex("^\\(?\\s*[A-Za-z_$][A-Za-z0-9_$]*\\s*=>\\s*\\{"),
    )
    val tailPattern = Regex("^\\s*\\)?\\s*(?:\\(\\s*\\))?\\s*;?\\s*$")
    for (pattern in patterns) {
        val match = pattern.find(code) ?: continue
        val open = match.range.last
        val close = findMatchingBrace(code, open) ?: continue
        val tail = code.substring(close + 1)
        if (tailPattern.matches(tail)) return code.substring(open + 1, close)
    }
    return code
}

/** 从 openIdx 的 `{` 起按花括号深度找配对 `}`，跳过字符串、模板字符串与注释中的括号 */
private fun findMatchingBrace(code: String, openIdx: Int): Int? {
    if (openIdx !in code.indices || code[openIdx] != '{') return null
    var depth = 0
    var i = openIdx
    var state = 0 // 0=代码 1=单引号 2=双引号 3=模板 4=行注释 5=块注释
    while (i < code.length) {
        val c = code[i]
        when {
            state == 4 -> {
                if (c == '\n') state = 0
                i++
            }
            state == 5 -> {
                if (c == '*' && i + 1 < code.length && code[i + 1] == '/') {
                    state = 0
                    i += 2
                } else i++
            }
            state == 1 || state == 2 || state == 3 -> {
                if (c == '\\' && i + 1 < code.length) {
                    i += 2
                    continue
                }
                val closer = if (state == 1) '\'' else if (state == 2) '"' else '`'
                if (c == closer) state = 0
                i++
            }
            c == '\'' -> { state = 1; i++ }
            c == '"' -> { state = 2; i++ }
            c == '`' -> { state = 3; i++ }
            c == '/' && i + 1 < code.length && code[i + 1] == '/' -> { state = 4; i += 2 }
            c == '/' && i + 1 < code.length && code[i + 1] == '*' -> { state = 5; i += 2 }
            c == '{' -> { depth++; i++ }
            c == '}' -> {
                depth--
                if (depth == 0) return i
                i++
            }
            else -> i++
        }
    }
    return null
}

private val ASYNC_FUNCTION_AHEAD = Regex("""^[ \t]*function\b""")
private val ASYNC_ARROW_PAREN_AHEAD = Regex("""^[ \t]*\([^)\n]*\)[ \t]*=>""")
private val ASYNC_ARROW_PARAM_AHEAD = Regex("""^[ \t]*[A-Za-z_$][A-Za-z0-9_$]*[ \t]*=>""")

/**
 * 去掉字符串与注释之外的 `await` 关键字；同时去掉修饰 `async` 函数/箭头函数的前缀
 * （本沙箱是同步执行，没有 Promise，async 只会让 Rhino 报 syntax error）。
 * 不会误删对象属性名 `await:` / 属性访问 `.await`，也会保留普通变量名 async。
 */
private fun stripAwaitKeyword(code: String): String {
    val out = StringBuilder(code.length)
    var i = 0
    var state = 0
    while (i < code.length) {
        val c = code[i]
        when {
            state == 0 && (c == '\'' || c == '"' || c == '`') -> {
                state = c.code
                out.append(c)
                i++
            }

            state == 0 && c == '/' && i + 1 < code.length && code[i + 1] == '/' -> {
                state = -1
                out.append("//")
                i += 2
            }

            state == 0 && c == '/' && i + 1 < code.length && code[i + 1] == '*' -> {
                state = -2
                out.append("/*")
                i += 2
            }

            state == 0 && (c.isLetter() || c == '_' || c == '$') -> {
                var j = i
                while (j < code.length && (code[j].isLetterOrDigit() || code[j] == '_' || code[j] == '$')) j++
                val word = code.substring(i, j)
                var k = j
                while (k < code.length && code[k].isWhitespace()) k++
                val rest = code.substring(j)
                val prevSignificant = out.lastOrNull { !it.isWhitespace() }
                val nextChar = if (k < code.length) code[k] else '\u0000'
                val isAwaitProperty = word == "await" && (nextChar == ':' || prevSignificant == '.')
                val stripAsync = word == "async" && (
                    ASYNC_FUNCTION_AHEAD.containsMatchIn(rest) ||
                        ASYNC_ARROW_PAREN_AHEAD.containsMatchIn(rest) ||
                        ASYNC_ARROW_PARAM_AHEAD.containsMatchIn(rest)
                    )
                if ((word == "await" && !isAwaitProperty) || stripAsync) {
                    i = k
                } else {
                    out.append(word)
                    i = j
                }
            }

            state == -1 -> {
                out.append(c)
                i++
                if (c == '\n') state = 0
            }

            state == -2 -> {
                out.append(c)
                i++
                if (c == '*' && i < code.length && code[i] == '/') {
                    out.append('/')
                    i++
                    state = 0
                }
            }

            state != 0 -> {
                out.append(c)
                i++
                if (c == '\\' && i < code.length) {
                    out.append(code[i])
                    i++
                } else if (c == state.toChar()) {
                    state = 0
                }
            }

            else -> {
                out.append(c)
                i++
            }
        }
    }
    return out.toString()
}
