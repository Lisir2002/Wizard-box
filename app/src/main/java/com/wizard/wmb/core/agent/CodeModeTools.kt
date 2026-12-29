package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.AiToolSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Code Mode 模型可见的三个元工具。
 *
 * 模型不再直接看到所有工具的 schema，只能：
 * 1. code_search 按关键词找工具；
 * 2. code_describe 查看选中工具的参数 schema 与审批策略；
 * 3. code_execute 写一段同步 JavaScript，经沙箱通过 tools.<name>({...}) 在宿主执行。
 */
object CodeModeTools {

    const val SEARCH = "code_search"
    const val DESCRIBE = "code_describe"
    const val EXECUTE = "code_execute"

    val VISIBLE_NAMES: Set<String> = setOf(SEARCH, DESCRIBE, EXECUTE)

    fun registry(registry: CodeModeRegistry): List<AgentTool> = listOf(
        search(registry),
        describe(registry),
        execute(),
    )

    private fun search(registry: CodeModeRegistry): AgentTool = AgentTool(
        spec = AiToolSpec(
            name = SEARCH,
            title = "搜索内部工具",
            description = "按意图关键词搜索内部工具，返回精简参数签名（含默认值，通常看完即可直接调用，无需再 code_describe）。" +
                "也可传 names 数组一次核对最多 20 个已知工具名的精简签名；query 留空时按分组列出全部工具。",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "query",
                            JSONObject().put("type", "string")
                                .put("description", "要查找的能力关键词（中文或英文）；留空则按分组列出全部工具，或配合 names 核对指定工具"),
                        )
                        .put(
                            "names",
                            JSONObject().put("type", "array")
                                .put("items", JSONObject().put("type", "string"))
                                .put("description", "可选：已知工具名数组（最多 20 个），一次返回它们的精简签名"),
                        )
                        .put(
                            "group",
                            JSONObject().put("type", "string")
                                .put("description", "可选，按分组过滤，例如 环境与命令、文件、网页与数据、记忆与任务、数学、会话控制"),
                        )
                        .put(
                            "limit",
                            JSONObject().put("type", "integer")
                                .put("description", "可选，最多返回条数，默认 6，范围 1-20；query 为空时最多列 60 个"),
                        ),
                ),
        ),
        run = searchRun@{ args ->
            val query = args.optString("query").trim()
            val group = args.optString("group").trim()
            val namesArg = args.optJSONArray("names")
            if (namesArg != null && namesArg.length() > 0) {
                val requested = (0 until minOf(namesArg.length(), 20))
                    .map { namesArg.optString(it).trim() }
                    .filter { it.isNotEmpty() }.distinct()
                return@searchRun ToolOutcome(formatNamesLookup(registry, requested))
            }
            val limit = args.optInt("limit", 6).coerceIn(1, 20)
            if (query.isEmpty()) {
                val list = registry.search("", group, 60)
                if (list.isEmpty()) {
                    ToolOutcome("没有匹配分组「" + group + "」的工具。可用分组：" + registry.groups.joinToString("、"), true)
                } else {
                    ToolOutcome(formatGroupedList(registry, list))
                }
            } else {
                val matches = registry.search(query, group, limit)
                if (matches.isEmpty()) {
                    ToolOutcome(
                        "没有找到与「" + query + "」匹配的工具。可用分组：" + registry.groups.joinToString("、") +
                            "；可以换更短或更通用的关键词（如 文件、搜索、任务、记忆、安装、数学、解方程、画图），或把 query 留空查看全部工具。",
                        true,
                    )
                } else {
                    ToolOutcome(formatMatches(registry, query, matches, group))
                }
            }
        },
    )

    private fun describe(registry: CodeModeRegistry): AgentTool = AgentTool(
        spec = AiToolSpec(
            name = DESCRIBE,
            title = "查看工具说明",
            description = "查看 1–10 个工具的紧凑参数约束清单（类型、默认值、可选值、对象字段）与说明，按完整字段条目输出不硬切。" +
                "仅当 code_search 返回的精简签名不足以确定复杂嵌套参数时才调用；一次最多查询 10 个工具。",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "names",
                            JSONObject().put("type", "array")
                                .put("description", "要查看说明的工具名列表，1-10 个，例如 [\"read_file\", \"search_files\"]")
                                .put("items", JSONObject().put("type", "string")),
                        )
                        .put(
                            "name",
                            JSONObject().put("type", "string")
                                .put("description", "可选，只查一个工具时可直接传工具名，如 \"shell\""),
                        ),
                ),
        ),
        run = { args ->
            val names = mutableListOf<String>()
            val single = args.optString("name").trim()
            if (single.isNotEmpty()) names += single
            val array = args.optJSONArray("names")
            if (array != null) {
                for (i in 0 until array.length()) {
                    val name = array.optString(i).trim()
                    if (name.isNotEmpty() && name !in names) names += name
                }
            }
            if (names.isEmpty()) {
                ToolOutcome("请提供要查看的工具名：用 name 传单个工具名，或用 names 传 1-10 个工具名。", true)
            } else if (names.size > 10) {
                ToolOutcome("一次最多查看 10 个工具，请分批查询。", true)
            } else {
                ToolOutcome(formatDescriptions(registry, names))
            }
        },
    )

    private fun execute(): AgentTool = AgentTool(
        spec = AiToolSpec(
            name = EXECUTE,
            title = "执行 Code Mode 脚本",
            description = "执行一段同步 JavaScript（Code Mode 沙箱），在脚本里编排和调用工作区工具，并只返回需要的摘要。" +
                "所有具体工具都不再直接暴露：先用 code_search 找到工具（也可用 code_search({names:[...]}) 一次核对多个签名），精简签名含默认值通常够用，参数复杂时再 code_describe。" +
                "规则：\n" +
                "1. tools.<工具名>({...}) 同步返回结果：既可按字符串使用（trim/length/indexOf/拼接/模板插值），又可读 .text（原始文本）、.ok（是否成功）、.data（结构化产物）、.error（失败原因）、.summary/.latex；失败抛 JS Error（错误文本含工具名、退出码/原因、原始参数与修复建议），可用 try/catch 或 tools.try 捕获。" +
                "1b. 进阶函数：tools.data(name,args) 返回 {ok:true,text,data,summary,latex}（优先取卡片结构化 data，免正则解析文本）；tools.try(name,args) 不抛业务异常返回 {ok,text,data,error?}；tools.batch([{tool:\"名\",args:{...}},...]) 批量一次执行（最多32项）并返回按输入顺序排列的 {ok,text,data,...} 数组（全批只读免审批时并发执行，含写/审批时自动串行）。" +
                "2. 也可以用 tools.call(\"工具名\", {...})；用 console.log/info/warn/error 打印，或用 return 返回结果，展示时输出过长会截断，但不会因为输出截断中止执行。" +
                "3. 沙箱是同步 JavaScript（ES5/ES6 子集），不支持 async/await、Promise、import/require、fetch、XMLHttpRequest、Node API，也不能直接访问文件系统或网络；文件与网络操作只能通过 tools.* 调宿主工具（shell 跑在精简 Alpine Linux，包管理只有 apk，禁 apt/dpkg，装包优先用 apk_tool）。不要写 TypeScript 类型标注、默认参数或 JSX。" +
                "3b. 语法硬性要求：函数声明必须写 `function 名称(参数) { ... }`（括号不能省）；对象字面量属性之间必须有逗号；直接写顶层同步逻辑，若定义 main() 必须显式调用 main()。语法错误会回显行号和源码行，按提示修正后再执行，不要原样重复。" +
                "4. 适合把多步操作写进一个脚本：循环、条件、JSON.parse/stringify、数组筛选与汇总；只打印或返回关键字段，不要把大段原始数据带回来。" +
                "5. 每次工具调用都回到宿主执行，原有的路径限制、结果裁剪和循环保护照常生效；高风险工具每次调用都会逐次弹出用户审批，包在脚本里也不能绕过；用户拒绝时该调用抛错。" +
                "6. 不设日常步数、调用次数或时长配额；长时间无进展或纯本地计算过久会挂起并附证据，可继续、中止或交模型改写；挂起 3 分钟未操作自动交回模型。默认每次执行都是全新执行（即使传了同名 stage 也不会回放旧结果）；只有明确要继续上一次中断/挂起的同一脚本时才同时传 stage 和 resume=true。\n" +
                "示例：\n" +
                "var out = tools.read_file({path: \"README.md\", offset: 1, limit: 40});\n" +
                "var lines = out.split(\"\\n\").filter(function (line) { return line.trim().length > 0; });\n" +
                "console.log(\"共 \" + lines.length + \" 行\");\n" +
                "return lines.slice(0, 10).join(\"\\n\");",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "code",
                            JSONObject().put("type", "string")
                                .put("description", "要执行的同步 JavaScript 代码：可在脚本里调用 tools.<工具名>({...})，用 console.log 或 return 返回摘要"),
                        )
                        .put(
                            "label",
                            JSONObject().put("type", "string")
                                .put("description", "可选，一句话说明这段脚本要做什么，用于操作卡片展示"),
                        )
                        .put(
                            "stage",
                            JSONObject().put("type", "string")
                                .put("description", "可选，阶段标识；仅用于标记可续跑阶段，普通执行不会因此跳过工具调用"),
                        )
                        .put(
                            "resume",
                            JSONObject().put("type", "boolean")
                                .put("description", "可选，默认 false（全新执行）；仅在明确恢复上次挂起/中断的同一脚本时传 true 回放已落账调用"),
                        ),
                )
                .put("required", JSONArray().put("code")),
        ),
        run = { ToolOutcome("code_execute 只能在聊天会话的工具轮次中执行。", true) },
    )

    private fun formatMatches(
        registry: CodeModeRegistry,
        query: String,
        matches: List<CodeToolMatch>,
        group: String,
    ): String = buildString {
        append("找到 ")
        append(matches.size)
        append(" 个与「")
        append(query)
        append("」相关的工具")
        if (group.isNotEmpty()) append("（分组：").append(group).append("）")
        append("，共 ").append(registry.tools.size).append(" 个。")
        append("精简签名（含默认值）通常已够用，仅复杂嵌套参数再用 code_describe，在 code_execute 里用 tools.<工具名>({...}) 调用：\n")
        matches.forEach { match ->
            append("- ")
            append(match.meta.name)
            append(" [").append(registry.riskLabel(match.tool)).append("]（")
            append(match.meta.group).append(" · ").append(match.tool.spec.title).append("）：")
            append(match.meta.summary)
            appendSignature(match.tool)
            append('\n')
        }
    }

    private fun formatGroupedList(registry: CodeModeRegistry, list: List<CodeToolMatch>): String = buildString {
        append("可用工具共 ").append(registry.tools.size).append(" 个，按分组列出；")
        append("精简签名（含默认值）通常已够用，仅复杂嵌套参数再用 code_describe：\n")
        list.groupBy { it.meta.group }.forEach { (group, items) ->
            append("【").append(group).append("】\n")
            items.forEach { match ->
                append("- ").append(match.meta.name).append(" [").append(registry.riskLabel(match.tool)).append("]：")
                append(match.meta.summary)
                appendSignature(match.tool)
                append('\n')
            }
        }
    }

    /** 追加一行精简参数签名：必填参数加 `*`，可选参数加 `?`，枚举值内联展示 */
    private fun StringBuilder.appendSignature(tool: AgentTool) {
        val signature = parameterSignature(tool)
        if (signature.isNotEmpty()) {
            append("\n  参数：").append(signature.joinToString(", "))
        }
    }

    /** 从工具参数 schema 生成精简签名，完整 JSON schema 仍由 code_describe 提供 */
    internal fun parameterSignature(tool: AgentTool): List<String> {
        val parameters = tool.spec.parameters
        val properties = parameters.optJSONObject("properties") ?: return emptyList()
        val requiredArray = parameters.optJSONArray("required") ?: JSONArray()
        val requiredNames = (0 until requiredArray.length())
            .map { requiredArray.optString(it) }
            .toSet()
        return properties.keys().asSequence().map { name ->
            val obj = properties.optJSONObject(name) ?: JSONObject()
            val type = obj.optString("type").ifBlank { "any" }
            val enumValues = obj.optJSONArray("enum")
            val enumSuffix = if (enumValues != null && enumValues.length() > 0) {
                " enum=" + (0 until enumValues.length()).joinToString("|") { enumValues.optString(it) }
            } else {
                ""
            }
            val defaultSuffix = if (obj.has("default") && !obj.isNull("default")) {
                "=${formatDefaultValue(obj.opt("default"))}"
            } else {
                ""
            }
            val mark = if (name in requiredNames) "*" else "?"
            "$name$mark: $type$enumSuffix$defaultSuffix"
        }.toList()
    }

    private fun formatNamesLookup(registry: CodeModeRegistry, requested: List<String>): String = buildString {
        val found = requested.mapNotNull { n -> registry.tool(n)?.let { Triple(n, it, registry.meta(n)) } }
        val missing = requested.filter { registry.tool(it) == null }
        append("按名称核对 ").append(found.size).append(" 个工具（精简签名含默认值，复杂嵌套再 code_describe）：")
        found.forEach { (n, tool, meta) ->
            append("\n- ").append(n).append(" [").append(registry.riskLabel(tool)).append("]（")
            append(meta?.group.orEmpty()).append(" · ").append(tool.spec.title).append("）：")
            append(meta?.summary.orEmpty())
            appendSignature(tool)
        }
        if (missing.isNotEmpty()) append("\n未找到工具：").append(missing.joinToString("、"))
    }

    private const val DESCRIBE_TOTAL_BUDGET = 14_000
    private const val DESCRIBE_SINGLE_BUDGET = 9_000

    private fun formatDefaultValue(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> if (value.length <= 36) value else value.take(36) + "…"
        else -> value.toString()
    }

    /** 紧凑字段行格式：不输出带缩进 JSON，按完整工具块与完整参数行截断，绝不剪断半截。 */
    private fun formatDescriptions(registry: CodeModeRegistry, names: List<String>): String {
        val blocks = mutableListOf<String>()
        val missing = mutableListOf<String>()
        var used = 0
        var omittedNames = emptyList<String>()

        for ((index, name) in names.withIndex()) {
            val tool = registry.tool(name)
            val meta = registry.meta(name)
            if (tool == null || meta == null) {
                missing.add(name)
                continue
            }
            val block = describeBlock(registry, tool, meta, index > 0)
            if (blocks.isNotEmpty() && used + block.length > DESCRIBE_TOTAL_BUDGET) {
                omittedNames = names.subList(index, names.size)
                break
            }
            blocks.add(block)
            used += block.length + 1
        }
        return buildString {
            append(blocks.joinToString("\n"))
            if (omittedNames.isNotEmpty()) {
                append("\n…（以下工具未展开，请分批 code_describe 或用 code_search(names=...) 查签名：")
                    .append(omittedNames.joinToString("、")).append("）")
            }
            if (missing.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                missing.forEach { append("未找到工具「").append(it).append("」；请先用 code_search 检索正确名称。\n") }
            }
        }.trimEnd()
    }

    private fun describeBlock(registry: CodeModeRegistry, tool: AgentTool, meta: CodeToolMeta, withLeadingGap: Boolean): String = buildString {
        if (withLeadingGap) append('\n')
        append("## ").append(tool.spec.name)
        append("（").append(meta.group).append(" · ").append(tool.spec.title).append("）\n")
        append("- 审批：").append(registry.approvalText(tool)).append('\n')
        if (meta.keywords.isNotEmpty()) append("- 关键词：").append(meta.keywords.joinToString("、")).append('\n')
        if (meta.aliases.isNotEmpty()) append("- 口语别名：").append(meta.aliases.joinToString("、")).append('\n')
        if (meta.notFor.isNotEmpty()) append("- 不适用（查询提到这些时应改用其它工具）：").append(meta.notFor.joinToString("、")).append('\n')
        append("说明：").append(tool.spec.description.trim().replace('\n', ' ')).append('\n')
        val parameters = tool.spec.parameters
        val properties = parameters.optJSONObject("properties") ?: JSONObject()
        val keys = properties.keys().asSequence().toList()
        if (keys.isEmpty()) {
            append("参数：无")
            return@buildString
        }
        val requiredArray = parameters.optJSONArray("required") ?: JSONArray()
        val requiredNames = (0 until requiredArray.length()).map { requiredArray.optString(it) }.toSet()
        append("参数（* 必填，? 可选；传给 tools.").append(tool.spec.name).append("({...})）：\n")
        val lines = keys.map { key -> paramLine(key, properties.optJSONObject(key) ?: JSONObject(), key in requiredNames) }
        var blockLen = length
        for ((idx, line) in lines.withIndex()) {
            if (idx > 0 && blockLen + line.length + 1 > DESCRIBE_SINGLE_BUDGET) {
                val rest = keys.drop(idx).joinToString(", ")
                append("  …（超长参数省略，其余参数名：").append(rest.take(200)).append("）\n")
                break
            }
            append(line).append('\n')
            blockLen += line.length + 1
        }
    }.trimEnd()

    private fun paramLine(name: String, obj: JSONObject, isRequired: Boolean): String {
        val mark = if (isRequired) "*" else "?"
        val type = when (obj.optString("type", "any")) {
            "integer" -> "int"
            "boolean" -> "bool"
            else -> obj.optString("type", "any").ifBlank { "any" }
        }
        val extras = mutableListOf<String>()
        obj.optJSONArray("enum")?.let { arr ->
            if (arr.length() > 0) {
                extras += "可选 " + (0 until arr.length()).joinToString("|") { arr.optString(it) }
            }
        }
        if (obj.has("default") && !obj.isNull("default")) extras += "默认 ${formatDefaultValue(obj.opt("default"))}"
        val bounds = mutableListOf<String>()
        if (obj.has("minimum")) bounds.add("≥${obj.opt("minimum")}")
        if (obj.has("maximum")) bounds.add("≤${obj.opt("maximum")}")
        if (bounds.isNotEmpty()) extras += bounds.joinToString(" ")
        obj.optJSONObject("properties")?.let { sub ->
            val subKeys = sub.keys().asSequence().toList()
            if (subKeys.isNotEmpty()) {
                extras += "子字段{" + subKeys.take(12).joinToString(",") + (if (subKeys.size > 12) "…" else "") + "}"
            }
        }
        obj.optJSONObject("items")?.let { itemObj ->
            val itemType = itemObj.optString("type")
            if (itemType.isNotBlank()) extras += "元素类型 $itemType"
        }
        val extraText = if (extras.isEmpty()) "" else "（" + extras.joinToString("，") + "）"
        val desc = obj.optString("description").replace('\n', ' ').trim()
        val descText = if (desc.isNotEmpty()) " — $desc" else ""
        return "  - $name$mark: $type$extraText$descText"
    }
}
