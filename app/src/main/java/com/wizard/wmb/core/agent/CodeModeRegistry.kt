package com.wizard.wmb.core.agent

import org.json.JSONObject

/**
 * 一个工具在 Code Mode 下的可检索元信息。
 *
 * 只描述「这个工具做什么、属于哪一组、是否修改状态」，完整的参数 schema
 * 仍然以工具自身声明为准，避免出现两份不一致的定义。
 */
data class CodeToolMeta(
    val name: String,
    val group: String,
    val summary: String,
    val keywords: List<String>,
    val readOnly: Boolean,
    /** 明确不适用的能力或应改用其他工具的场景，用于检索降权与 code_describe 提示 */
    val notFor: List<String> = emptyList(),
    /** 用户常用口语别名，权重高于普通关键词 */
    val aliases: List<String> = emptyList(),
)

/** 一次工具检索的结果 */
data class CodeToolMatch(
    val tool: AgentTool,
    val meta: CodeToolMeta,
    val score: Int,
)

/**
 * Code Mode 统一工具注册表。
 *
 * 模型可见的工具只有 code_search / code_describe / code_execute，现有全部工具
 * 经由本注册表在沙箱脚本里通过 tools.<name>(...) 调用；后续新增工具只要加进
 * [AgentTools.registry] 并补齐元信息，就会自动出现在检索与描述结果中。
 */
class CodeModeRegistry(val tools: List<AgentTool>) {

    private val byName: Map<String, AgentTool> = tools.associateBy { it.spec.name }
    private val metaByName: Map<String, CodeToolMeta> = tools.associate { tool ->
        val meta = METADATA[tool.spec.name] ?: fallbackMeta(tool)
        tool.spec.name to meta
    }

    val names: List<String> get() = tools.map { it.spec.name }
    val groups: List<String> get() = metaByName.values.map { it.group }.distinct().sorted()

    fun tool(name: String): AgentTool? = byName[name.trim()]

    fun meta(name: String): CodeToolMeta? = metaByName[name.trim()]

    /** 已登记元信息的工具名集合，用于校验注册表与元信息条目一一对应 */
    fun metadataNames(): Set<String> = METADATA.keys

    fun requiresApproval(tool: AgentTool, args: JSONObject): Boolean = tool.requiresApproval(args)

    /** 审批策略的人读说明，供 code_describe 返回 */
    fun approvalText(tool: AgentTool): String = when {
        tool.needsApproval -> "每次调用都需要用户审批"
        tool.approvalCheck != null -> "按 action 判断，修改/删除/恢复类操作需要用户审批"
        metaByName[tool.spec.name]?.readOnly == true -> "只读，无需审批"
        else -> "无需审批"
    }

    /** 搜索提示标签：只读 / 需审批 / 会话操作 */
    fun riskLabel(tool: AgentTool): String = when {
        tool.needsApproval -> "需审批"
        tool.approvalCheck != null -> "按操作审批"
        metaByName[tool.spec.name]?.readOnly == true -> "只读"
        else -> "无需审批"
    }

    /**
     * 按关键词检索工具。
     *
     * 支持工具名、标题、说明、分组与关键词匹配；对中文查询额外按二元组重合度评分，
     * 因此「搜索网页」「写文件」这类连续中文词也能命中对应的英文工具名。
     */
    fun search(query: String, group: String = "", limit: Int = 6): List<CodeToolMatch> {
        val q = query.trim().lowercase()
        val groupFilter = group.trim().lowercase()
        val candidates = tools.filter { tool ->
            if (groupFilter.isEmpty()) return@filter true
            val meta = metaByName.getValue(tool.spec.name)
            meta.group.lowercase().contains(groupFilter) || groupFilter.contains(meta.group.lowercase())
        }
        if (q.isEmpty()) {
            return candidates.take(limit.coerceAtLeast(1)).map { tool ->
                CodeToolMatch(tool, metaByName.getValue(tool.spec.name), 0)
            }
        }
        val tokens = q.split(Regex("[\\s,，、/|]+")).filter { it.isNotEmpty() }
        val queryBigrams = bigrams(q)
        val matches = candidates.mapNotNull { tool ->
            val meta = metaByName.getValue(tool.spec.name)
            val name = tool.spec.name.lowercase()
            val title = tool.spec.title.lowercase()
            val summary = meta.summary.lowercase()
            val keywords = meta.keywords.joinToString(" ").lowercase()
            val aliases = meta.aliases.joinToString(" ").lowercase()
            val positive = listOf(name, title, summary, keywords, aliases, meta.group.lowercase()).joinToString(" ")
            val description = tool.spec.description.lowercase()
            val haystack = positive + " " + description
            var score = 0
            var tokenHits = 0
            if (name == q) score += 120
            if (meta.aliases.any { it.lowercase() == q }) score += 60
            if (keywords.contains(q)) score += 45
            if (aliases.contains(q)) score += 30
            if (summary.contains(q) || title.contains(q)) score += 20
            tokens.forEach { token ->
                var hit = false
                if (name.contains(token)) { score += 40; hit = true }
                if (meta.aliases.any { it.lowercase().contains(token) }) { score += 16; hit = true }
                if (title.contains(token)) { score += 24; hit = true }
                if (keywords.contains(token)) { score += 18; hit = true }
                if (summary.contains(token)) { score += 12; hit = true }
                if (description.contains(token)) { score += 3; hit = true }
                if (hit) tokenHits++
            }
            // 反例降权：查询命中「明确不适用」且不在本工具正向描述里时，强压分数，避免相邻数学工具误选
            val negativeHits = meta.notFor.count { phrase ->
                val p = phrase.lowercase()
                if (p.isEmpty()) return@count false
                q.contains(p) || tokens.any { token -> token.length >= 2 && p.contains(token) && !positive.contains(token) }
            }
            if (negativeHits > 0) score -= negativeHits * 90
            if (q.length >= 2 && queryBigrams.isNotEmpty()) {
                val target = bigrams(haystack)
                val overlap = queryBigrams.count { it in target }
                score += overlap * 7
                score += (overlap.toDouble() / queryBigrams.size * 30).toInt()
            }
            if (tokens.isNotEmpty()) {
                score += (tokenHits.toDouble() / tokens.size * 20).toInt()
            }
            if (score > 0) CodeToolMatch(tool, meta, score) else null
        }
        return matches
            .sortedWith(compareByDescending<CodeToolMatch> { it.score }.thenBy { it.meta.name })
            .take(limit.coerceIn(1, 20))
    }

    private fun bigrams(text: String): Set<String> {
        if (text.length < 2) return emptySet()
        val result = LinkedHashSet<String>()
        for (i in 0 until text.length - 1) result += text.substring(i, i + 2)
        return result
    }

    private fun fallbackMeta(tool: AgentTool): CodeToolMeta = CodeToolMeta(
        name = tool.spec.name,
        group = "其他",
        summary = tool.spec.description.lineSequence().firstOrNull()?.trim().orEmpty().take(80),
        keywords = listOf(tool.spec.title, tool.spec.name),
        readOnly = !tool.needsApproval && tool.approvalCheck == null,
    )

    companion object {
        /** 现有全部工具的元信息；新增工具时必须同步补一行，单测会校验没有遗漏 */
        val METADATA: Map<String, CodeToolMeta> = listOf(
            CodeToolMeta("list_tools", "环境与命令", "列出容器内可用的命令与常用工具，确认环境里有什么。", listOf("工具列表", "列出工具", "命令", "容器", "工具", "list", "tools", "command"), true),
            CodeToolMeta("shell", "环境与命令", "在容器里执行一条 shell 命令，返回退出码与输出；输出过长会落盘并截断。", listOf("命令", "终端", "执行", "脚本", "运行命令", "shell", "bash", "sh", "run", "command"), false),
            CodeToolMeta("apk_tool", "环境与命令", "一键检查环境（check）、按 Alpine 真实索引纠正包名并加锁安装（install，跳过无效包与已装包）、repair 修复 world、service 自动初始化并后台托管启动 MariaDB 数据库服务。", listOf("安装", "安装软件", "软件包", "apk", "package", "python", "依赖", "环境", "环境检查", "检查环境", "php", "mariadb", "mysql", "启动数据库", "启动服务", "数据库服务", "service", "修复软件源", "world", "包名错误", "锁冲突"), false),
            CodeToolMeta("job", "环境与命令", "管理后台任务：启动、查看状态与日志、停止、列出。", listOf("后台任务", "后台", "任务", "服务", "日志", "常驻", "job", "background", "server"), false),
            CodeToolMeta("port", "环境与命令", "查看/管理 QEMU 虚拟机到手机本机的端口映射规则：所有虚拟机内 TCP 监听端口会自动映射到 127.0.0.1（80→8080、443→8443，冲突自动分配），用 action=list 拿真实 previewUrl；action=add/remove 仅用于手动补充或删除。", listOf("端口转发", "端口映射", "端口预览", "手机访问", "预览地址", "转发", "port", "forward", "hostfwd", "preview"), false),
            CodeToolMeta("preview_url", "环境与命令", "获取虚拟机服务的手机访问地址，可传 guest_port 精确取地址。", listOf("手机访问", "手机打开", "访问地址", "预览地址", "网址", "链接", "端口映射", "open", "url", "access", "preview_url"), false),
            CodeToolMeta("clipboard", "设备", "写入或清空本机系统剪贴板：action=copy 需 text，原样写入长文本/多行/中文/emoji/符号，只返回长度行数等元信息，不返回或记录正文；action=clear 清空；配合 device(action=paste) 绕过输入法切换/输入失败。工具不按密码框/验证码框/搜索框预拦截，不做敏感词/字段黑名单；不强制每次粘贴后清空，本轮对话结束统一清空剪贴板（不清空/恢复用户原剪贴板快照）；Android 13+ 尽量设置 EXTRA_IS_SENSITIVE，失败如实返回原因；正文不写日志/聊天/记忆。", listOf("剪贴板", "复制", "写入剪贴板", "粘贴", "长文本", "输入", "emoji", "clipboard", "copy", "paste", "clear"), false),
            CodeToolMeta("device", "设备", "查看或操作本机 Android 设备：看界面/找按钮/判断当前页面一律首选 ui 获取结构化 UI 树（with_screen 附截图、find 过滤、失败/节点过稀自动附截图；优先用 node 编号或 text/desc 操作，不要凭截图目测坐标点击）；screen 看屏幕画面流（frames 1~4、interval_ms），默认 with_ui=true 会同步当前 UI 树存入快照可直接用 node/text 操作，with_ui=false 仅看动效，不要习惯性用 screen 代替 ui；status/info 查连接与设备信息；ime 查默认输入法与已启用/已安装输入法；tap/long_press 优先 node/text/desc，其次坐标（坐标点击可带最近节点提示，点击后返回 ui 确认）；swipe 支持坐标或 direction；scroll 按方向语义滚动；所有触摸自动避让屏幕边缘系统手势区；key/input_text（input_text 结合默认输入法自动选择直接输入或内置输入法、重聚焦重试、恢复原输入法、自动回退、replace、editor_action）；release 结束会话。paste 把当前剪贴板粘贴到焦点输入框（可先传 node/text/desc/x,y 定位；replace 先全选/清空，editor_action 复用 input_text 的 go/search/send/next/done/previous 提交语义，verify 默认回读验证）：按可用性依次尝试无障碍 ACTION_PASTE（微信复用内置无障碍桥）→ ADB KEYCODE_PASTE(279) → 长按输入框并在 UI 树精确查找粘贴/Paste 节点点击，失败返回 reason=paste_unavailable 并提示回退 input_text，不盲点随机菜单；无法回读时如实说明“已执行粘贴动作、无法回读确认”，不虚报成功；工具层不按密码框/验证码框/搜索框预拦截，是否输入敏感内容由模型按行为规范判断。长文本/中文/emoji/输入法切换异常可先 clipboard(action=copy, text=...) 再 device(action=paste)，连续粘贴多个输入框无需每次清空；剪贴板正文不写日志/聊天/记忆，本轮对话结束统一清空剪贴板（也可 clipboard(action=clear)）。首次需用户在对话弹窗确认仅查看/可操作、采样方式与权限生效范围（本轮对话，默认/对话页面/本工作区）；确认前不抓帧/不开输入法/不发通知；每轮回答结束自动删除本轮采样图像并暂停后台采样，本轮范围撤销授权并恢复输入法，对话页面/本工作区范围下一轮授权仍有效时自动恢复；离开对话页只撤销属于该页的对话页面授权，手动停止/断开连接/关闭设备控制/切换工作区/重启应用后失效。操作手机时是用户的操作代理：支付确认前停手交还用户本人，不代填密码/验证码/人脸/指纹，不确认免密/自动续费/转账/红包/充值/下单付款；对外发送按用户需求决定并统一遵守行为规范，不扩大对象或内容；验证码/人脸/指纹/支付密码/风控弹窗/登录失效交还用户。需在「设置 → 设备控制」开启总开关并配对，不支持局域网其他设备或自行配对。微信（com.tencent.mm）界面优先走内置微信兼容无障碍抓树（返回 ui_source: \"wechat_a11y\" 与完整节点树，可直接用 node/text/desc 操作）；若返回 reason=wechat_a11y_disabled/wechat_a11y_not_connected/wechat_a11y_withheld，按原因引导用户到「设置 → 权限管理」开启/检查「微信兼容读取（无障碍）」或说明命中微信版本限制，不要改用普通 uiautomator 混淆/空树，也不要凭截图猜坐标。", listOf("设备", "本机", "手机", "手机信息", "设备信息", "设备状态", "无线调试", "adb", "连接状态", "电量", "分辨率", "屏幕", "截图", "看屏", "画面", "点击", "滑动", "滚动", "长按", "按键", "输入文字", "输入法", "ime", "自动化", "ui", "screen", "tap", "swipe", "scroll", "input_text", "device", "微信", "无障碍"), false),
            CodeToolMeta("app", "设备", "查看与打开手机本机已安装的外部应用：list 列出可启动应用（包名+名称），search 按名称或包名搜索，open 传 package 或 name 直接启动应用；比在桌面找图标或点坐标更可靠，打开后界面变化需重新 device(action=ui)。", listOf("应用", "打开应用", "启动应用", "外部应用", "应用列表", "已安装应用", "包名", "打开微信", "微信", "app", "launch", "open", "package", "list", "search"), false),
            CodeToolMeta("read_file", "文件", "按行分页读取容器内文本文件，支持 offset 与 limit。", listOf("读文件", "读取文件", "读取", "文件", "查看", "内容", "read", "file", "cat", "page"), true),
            CodeToolMeta("write_file", "文件", "写入或追加工作区文件，内容较大时分块写入。", listOf("写文件", "写入文件", "写入", "创建", "文件", "保存", "write", "file", "save"), false),
            CodeToolMeta("edit_file", "文件", "对已有文本文件做精确字符串替换编辑。", listOf("改文件", "修改文件", "编辑", "修改", "替换", "更新", "edit", "file", "replace"), false),
            CodeToolMeta("apply_patch", "文件", "应用统一的多文件补丁（diff/patch）。", listOf("打补丁", "应用补丁", "补丁", "patch", "diff", "修改", "apply"), false),
            CodeToolMeta("list_dir", "文件", "列出目录内容，可递归查看多层目录。", listOf("列目录", "查看目录", "目录", "列表", "文件夹", "ls", "list", "dir"), true),
            CodeToolMeta("make_dir", "文件", "创建目录，可一次创建多级父目录。", listOf("创建目录", "新建目录", "文件夹", "mkdir", "make", "dir"), false),
            CodeToolMeta("copy_path", "文件", "复制文件或目录，复制目录需 recursive。", listOf("复制", "拷贝", "copy", "cp", "文件", "目录"), false),
            CodeToolMeta("move_path", "文件", "移动或重命名文件、目录。", listOf("移动文件", "重命名", "move", "mv", "rename"), false),
            CodeToolMeta("delete_path", "文件", "删除文件或目录，删除目录需 recursive。", listOf("删除文件", "删文件", "删除", "移除", "delete", "rm", "remove"), false),
            CodeToolMeta("search_files", "文件", "使用 ripgrep（rg）搜索文本内容，args 原样透传，支持末尾 | head [-n N] 截断输出。", listOf("搜索内容", "搜索文件", "搜文件", "查找", "文本", "grep", "rg", "ripgrep", "search", "file"), true),
            CodeToolMeta("find_files", "文件", "按文件名 glob 查找文件或目录，按修改时间从新到旧返回。", listOf("查找文件", "找文件", "文件名", "glob", "find", "files"), true),
            CodeToolMeta("stat_path", "文件", "查看路径类型、大小、权限、修改时间与软链接目标。", listOf("属性", "状态", "大小", "权限", "stat", "info"), true),
            CodeToolMeta("chmod_path", "文件", "修改文件或目录的权限位。", listOf("权限", "chmod", "permission", "mode"), false),
            CodeToolMeta("diff_file", "文件", "查看文件的标准统一 diff：对比检查点或对比两个文件。", listOf("差异", "diff", "比较", "文件", "改动"), true),
            CodeToolMeta("extract_data", "网页与数据", "从工作区 JSON/HTML 文件的内嵌数据中取结构摘要或按路径分页提取字段。", listOf("提取数据", "数据提取", "提取", "JSON", "HTML", "解析", "内嵌", "extract", "data", "RENDER_DATA"), true),
            CodeToolMeta("http_request", "网页与数据", "在容器内发起一次 HTTP 请求（GET/POST 等）。", listOf("HTTP", "请求", "接口", "API", "request", "post", "get"), false),
            CodeToolMeta("download_file", "网页与数据", "把 URL 内容下载到工作区文件，可覆盖已存在文件。", listOf("下载", "URL", "download", "http", "文件"), false),
            CodeToolMeta("web_search", "网页与数据", "网页搜索：公开免密钥搜索，单 query 参数，返回带编号的结果、链接与摘录。", listOf("搜索网页", "网页搜索", "搜索", "网页", "搜索引擎", "web", "search", "query", "实时", "最新", "资料", "parallel"), true),
            CodeToolMeta("web_fetch", "网页与数据", "抓取网页内容：宿主直连，format=text 提取可读正文，format=html 返回原始 HTML。", listOf("抓取网页", "网页抓取", "抓取", "网页", "正文", "链接", "fetch", "url", "web", "html", "text"), true),
            CodeToolMeta("memory_search", "记忆与任务", "只读检索三级作用域记忆向量库（对话 / 工作区 / 全局），支持语义检索、最近记忆与记忆库状态。", listOf("长期记忆", "记忆", "回忆", "检索记忆", "查询记忆", "搜索记忆", "向量", "pgvector", "数据库", "状态", "memory", "search", "recent", "status"), true),
            CodeToolMeta("memory_save", "记忆与任务", "保存一条记忆到指定作用域，默认工作区级；支持 kind='experience' 保存已验证排障经验供后续自动召回；非隐私稳定偏好/写作风格/阅读口味/常用设置可自动写入长期记忆，聊天原文、联系人关系、地址、行程、订单、健康/财务/身份信息、验证码等隐私不自动写，边界不清按隐私；写入全局级需用户审批，相似内容按同作用域指纹/高相似自动去重强化，矛盾新结论请用 memory_review(update/supersede)。", listOf("保存记忆", "记住", "写入记忆", "长期记忆", "排障经验", "踩坑经验", "已验证经验", "经验沉淀", "保存偏好", "记忆类型", "作用域", "隐私", "memory", "save", "store", "remember", "experience"), false),
            CodeToolMeta("memory_review", "记忆与任务", "记忆生命周期管理：查看/审批全局记忆提升，更新记忆、合并重复记忆、用新结论取代旧记忆、归档/恢复、查看关联记忆与自动整理重复项。", listOf("整理记忆", "更新记忆", "合并记忆", "取代记忆", "删除记忆", "归档记忆", "恢复记忆", "关联记忆", "联想", "待审批", "全局记忆", "记忆审批", "清理记忆", "审批", "memory", "review", "pending", "approve", "delete", "update", "merge", "supersede", "archive", "related", "organize"), false),
            CodeToolMeta("memory_schema", "记忆与任务", "只读查看两张记忆表的列、类型、可空性、默认值、索引、向量维度与已安装扩展版本，不执行任意 SQL。", listOf("表结构", "数据库结构", "字段", "列", "索引", "向量维度", "向量", "pgvector", "扩展", "schema", "index", "memory"), true),
            CodeToolMeta("attachment_list", "附件与文件", "列出当前会话收件箱内的附件：原始名、类型、标签、大小、处理状态与已生成产物，只读不写工作区。", listOf("附件", "发送文件", "文件清单", "图片", "文档", "收件箱", "attachment", "list", "file", "upload"), true),
            CodeToolMeta("attachment_inspect", "附件与文件", "查看单个附件的 MIME、判定类型、标签、大小、SHA-256、基础元信息、产物路径与当前能力说明。", listOf("附件详情", "文件信息", "类型", "大小", "哈希", "元信息", "附件查看", "attachment", "inspect", "detail", "meta"), true),
            CodeToolMeta("attachment_extract", "附件与文件", "为附件生成模型友好产物：文本副本与语言标注、文档正文首页与完整性标记、图像尺寸、压缩包安全条目清单；旧格式暂不支持时只说明原因。", listOf("提取附件", "文本副本", "图像尺寸", "压缩包清单", "解析文件", "可读副本", "document", "attachment", "extract", "parse", "text"), true),
            CodeToolMeta("document_extract", "附件与文件", "按工作区路径或附件编号提取 docx/xlsx/pptx/odt/ods/odp/pdf 归一化正文并按行分页，输出 [正文] + 行段 footer + 源 + 正文副本；加密/类型不符/旧格式/损坏显式返回错误码。", listOf("读取文档", "文档正文", "Word", "Excel", "PPT", "PDF", "正文提取", "分页", "document", "extract", "docx", "xlsx", "pptx", "pdf"), true),
            CodeToolMeta("attachment_read", "附件与文件", "按行段读取单个文本/代码附件的归一化副本，超出范围的行被裁剪，二进制附件不提供正文。", listOf("读取附件", "分段读取", "代码片段", "行段", "文本副本", "attachment", "read", "segment", "lines", "text"), true),
            CodeToolMeta("attachment_import", "附件与文件", "把收件箱附件复制到当前工作区，可指定相对路径；覆盖、可执行内容与安装应用需用户确认。", listOf("导入工作区", "保存附件", "复制到工作区", "覆盖文件", "attachment", "import", "workspace", "copy", "save"), false),
            CodeToolMeta("image_slice", "附件与文件", "长图按块高切分或按 ROI 裁剪局部，返回切片 id、坐标、宽高与重叠信息，并把切片图像直接随工具结果送给多模态模型查看；当前模型不支持多模态看图时直接返回失败并提示用户换模型，不改用 OCR。", listOf("切片", "裁剪", "长图", "截图", "局部", "ROI", "image", "slice", "crop", "tile", "读图", "多模态"), true),
            CodeToolMeta("video_frames", "附件与文件", "按时间间隔从视频均匀抽帧，返回帧 id、时间戳与尺寸，并把帧图像直接随工具结果送给多模态模型查看；附帧台账与内容通道状态。当前模型不支持多模态看图时直接返回失败并提示用户换模型。", listOf("视频", "抽帧", "帧", "画面", "时间戳", "视频帧", "video", "frame", "frames", "thumbnail", "多模态"), true),
            CodeToolMeta("todo", "记忆与任务", "读取或写入当前任务清单，用于多步骤计划跟踪。", listOf("任务", "计划", "待办", "清单", "todo", "plan"), false),
            CodeToolMeta("scratch", "记忆与任务", "查看当前任务临时目录占用与临时记忆摘要，或清理临时目录（需审批）。", listOf("临时目录", "草稿", "清理", "scratch", "tmp"), false),
            CodeToolMeta("task_memory", "记忆与任务", "读写当前任务的临时记忆（目标、已验证结论、下一步和产物），跨轮次与上下文压缩保留。", listOf("临时记忆", "任务记忆", "任务进度", "工作笔记", "草稿", "task_memory", "scratch", "memory", "progress"), false),
            CodeToolMeta("checkpoint", "记忆与任务", "创建、列出或恢复工作区检查点；对比差异请用 diff_file。", listOf("检查点", "快照", "回滚", "恢复", "checkpoint", "backup", "restore"), false),
            CodeToolMeta("workspace_status", "记忆与任务", "查看工作区整体概况：文件统计、任务清单、最近检查点、临时目录与记忆库状态。", listOf("工作区状态", "工作区", "概况", "状态", "workspace", "status"), true),
            CodeToolMeta("ask_user", "会话控制", "向用户展示结构化选择题并等待回答，一次最多 4 题。", listOf("询问用户", "向用户提问", "提问", "询问", "用户", "选择", "澄清", "ask", "question"), false),
            CodeToolMeta("context_compress", "会话控制", "主动把更早的对话上下文压缩成摘要，释放上下文空间。", listOf("压缩上下文", "压缩", "上下文", "摘要", "context", "compress", "token"), false),
            CodeToolMeta(
                "math_calc", MathTools.GROUP, "对已给出的数学表达式求值（精确有理数或浮点），不做化简、解方程、求导或作图。",
                listOf("计算", "求值", "数值计算", "算式", "表达式求值", "sin", "cos", "log", "阶乘", "百分比", "根号", "calc", "evaluate", "expression"),
                true,
                notFor = listOf("解方程", "化简", "因式分解", "求导", "积分", "画图", "作图", "矩阵"),
                aliases = listOf("算一下", "计算", "求值", "算表达式", "精确计算", "数值计算", "calculator"),
            ),
            CodeToolMeta(
                "math_algebra", MathTools.GROUP, "代数恒等变形：化简、展开、因式分解、配方、表达式代入，输出步骤与等价校验。",
                listOf("化简", "展开", "因式分解", "分解因式", "配方", "配方完成", "代入", "恒等变形", "多项式", "代数", "algebra", "simplify", "expand", "factor", "complete square"),
                true,
                notFor = listOf("解方程", "解不等式", "求导", "积分", "数值求值", "画图"),
                aliases = listOf("化简", "因式分解", "展开式子", "配方", "合并同类项"),
            ),
            CodeToolMeta(
                "math_solve", MathTools.GROUP, "解一元方程、一元不等式与多元线性方程组，输出解集、步骤与验根。",
                listOf("解方程", "求根", "方程", "不等式", "解集", "方程组", "线性方程组", "根", "solve", "equation", "roots", "inequality"),
                true,
                notFor = listOf("化简", "因式分解", "求导", "积分", "画图", "数值求值"),
                aliases = listOf("解方程", "求根", "解不等式", "解方程组", "求解方程", "方程求解", "解出x"),
            ),
            CodeToolMeta(
                "math_verify", MathTools.GROUP, "独立校验已有结论：验根、恒等式、真值关系、导数、定积分与极限，给出是否通过、反例或误差。",
                listOf("验证", "校验", "核对答案", "验根", "检验", "恒等式", "反例", "verify", "check", "validate"),
                true,
                notFor = listOf("求根", "化简", "因式分解", "作图"),
                aliases = listOf("验证答案", "检验答案", "验算", "核对", "检查对不对"),
            ),
            CodeToolMeta(
                "math_calculus", MathTools.GROUP, "微积分与函数分析：求导、积分（符号优先、定积分数值兜底）、极限、泰勒展开、单调性/极值/拐点分析。",
                listOf("求导", "导数", "微分", "积分", "定积分", "不定积分", "极限", "泰勒展开", "曲线分析", "单调区间", "极值", "拐点", "calculus", "derivative", "integral", "limit", "taylor"),
                true,
                notFor = listOf("解方程", "画图", "画函数", "矩阵", "化简"),
                aliases = listOf("求导", "积分", "求极限", "泰勒展开", "导数", "微积分", "求极值"),
            ),
            CodeToolMeta(
                "math_linalg", MathTools.GROUP, "线性代数：行列式、逆矩阵、RREF、秩、线性方程组、特征值/特征向量、最小二乘、矩阵乘法、点积/叉积/范数。",
                listOf("矩阵", "行列式", "逆矩阵", "秩", "特征值", "特征向量", "线性方程组", "最小二乘", "转置", "点积", "叉积", "向量范数", "linear algebra", "matrix", "determinant", "inverse", "eigen", "rank"),
                true,
                notFor = listOf("解一元方程", "化简", "求导", "画图", "单位换算"),
                aliases = listOf("矩阵运算", "算行列式", "求逆矩阵", "特征值", "线性代数", "解矩阵", "矩阵乘法"),
            ),
            CodeToolMeta(
                "math_stats", MathTools.GROUP, "概率统计：描述统计、分位数、概率分布（正态/t/卡方/二项/泊松等）、置信区间、t 检验、相关与多项式回归。",
                listOf("统计", "平均值", "均值", "标准差", "方差", "中位数", "分位数", "概率", "正态分布", "置信区间", "t检验", "相关系数", "回归", "stats", "statistics", "probability", "distribution", "regression"),
                true,
                notFor = listOf("画图", "画图表", "矩阵", "解方程", "单位换算"),
                aliases = listOf("统计", "算均值", "算方差", "标准差", "正态分布", "概率计算", "置信区间", "回归分析"),
            ),
            CodeToolMeta(
                "math_discrete", MathTools.GROUP, "离散数学与数论：gcd/lcm、质因数分解、素性、模逆/快速幂/CRT、阶乘与组合/排列、二项式系数、数列、命题逻辑真值表、集合、图论最短路与最小生成树。",
                listOf("数论", "质因数", "素数", "最大公约数", "最小公倍数", "同余", "阶乘", "组合数", "排列数", "二项式", "数列", "斐波那契", "真值表", "逻辑", "集合", "图论", "最短路", "最小生成树", "discrete", "number theory", "prime", "gcd", "combinatorics", "truth table", "graph"),
                true,
                notFor = listOf("解方程", "矩阵", "统计", "画函数", "作图"),
                aliases = listOf("数论", "最大公约数", "最小公倍数", "质因数分解", "组合数", "排列数", "真值表", "最短路", "最小生成树", "数列"),
            ),
            CodeToolMeta(
                "math_optimize", MathTools.GROUP, "数学优化：至多 4 变量的线性规划（顶点枚举，可最大化/最小化）与至多 6 变量的 Nelder–Mead 数值优化。",
                listOf("优化", "线性规划", "最大值", "最小值", "约束", "目标函数", "最优解", "数值优化", "optimize", "linear programming", "maximize", "minimize", "nelder mead"),
                true,
                notFor = listOf("解方程", "求导", "画图", "统计"),
                aliases = listOf("线性规划", "求最大值", "求最小值", "最优化", "约束优化"),
            ),
            CodeToolMeta(
                "math_plot", MathTools.GROUP, "生成可交互二维函数图象：显式/分段/参数/极坐标/隐函数/不等式区域，特征点、切线、积分阴影与参数滑杆。",
                listOf("画函数", "函数图像", "绘图", "作图", "曲线", "切线", "极坐标", "参数曲线", "隐函数", "积分阴影", "plot", "graph", "function plot", "curve", "tangent", "polar"),
                true,
                notFor = listOf("三维", "立体", "几何图形", "三角形", "圆锥曲线", "统计图", "柱状图", "饼图"),
                aliases = listOf("画图", "画函数图像", "函数图像", "画曲线", "作图", "画函数", "切线", "Plot函数"),
            ),
            CodeToolMeta(
                "math_geometry2d", MathTools.GROUP, "平面几何与圆锥曲线：三角形全要素、圆/椭圆/抛物线/双曲线、线线/线圆锥/圆圆交点、切线、多边形与平面变换。",
                listOf("平面几何", "几何", "三角形", "外接圆", "内心", "圆锥曲线", "圆", "椭圆", "抛物线", "双曲线", "交点", "切线", "多边形", "几何变换", "geometry", "conic", "triangle", "circle", "polygon"),
                true,
                notFor = listOf("函数图像", "三维", "立体", "柱状图", "解方程"),
                aliases = listOf("平面几何", "几何", "三角形", "圆锥曲线", "求交点", "圆的切线", "多边形", "几何变换"),
            ),
            CodeToolMeta(
                "math_solid", MathTools.GROUP, "三维立体几何：柱/锥/台/球/半球/正多面体/旋转体/组合体，解析计算体积表面积并生成可旋转剖面的三维场景。",
                listOf("立体几何", "三维", "3D", "体积", "表面积", "圆柱", "圆锥", "球", "棱柱", "棱锥", "棱台", "圆台", "正多面体", "旋转体", "solid", "volume", "surface area", "polyhedron", "cylinder", "sphere"),
                true,
                notFor = listOf("平面几何", "二维", "函数图像", "画图", "统计图"),
                aliases = listOf("立体几何", "三维", "体积", "表面积", "圆柱", "圆锥", "球体", "棱锥", "正多面体", "旋转体"),
            ),
            CodeToolMeta(
                "data_chart", MathTools.GROUP, "把分类/数值数据画成可交互柱状图、折线图、饼图、散点图、面积图或直方图，并给出洞察。",
                listOf("柱状图", "折线图", "饼图", "散点图", "面积图", "直方图", "统计图", "图表", "可视化", "chart", "bar chart", "line chart", "pie", "histogram", "scatter"),
                true,
                notFor = listOf("函数图像", "曲线", "三维", "立体", "几何", "解方程"),
                aliases = listOf("柱状图", "折线图", "饼图", "散点图", "直方图", "统计图", "画图表"),
            ),
            CodeToolMeta(
                "unit_convert", MathTools.GROUP, "同类物理量单位换算：长度、质量、时间、温度、面积、体积、速度、压强、能量、功率、角度、数据量等，附换算因子与反向校验；可列出分类。",
                listOf("单位换算", "换算", "公里", "米", "厘米", "千克", "摄氏度", "华氏度", "升", "km/h", "mph", "GB", "MB", "角度", "弧度", "焦耳", "千焦", "单位", "convert", "unit conversion"),
                true,
                notFor = listOf("汇率", "货币", "解方程", "画图"),
                aliases = listOf("单位换算", "换算单位", "公里换算", "摄氏转华氏", "长度换算", "重量换算", "字节换算", "角度弧度"),
            ),
        ).associateBy { it.name }
    }
}