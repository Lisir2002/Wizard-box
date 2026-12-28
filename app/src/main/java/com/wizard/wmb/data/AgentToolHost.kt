package com.wizard.wmb.data

import android.content.Context
import android.net.Uri
import com.wizard.wmb.core.agent.CheckpointInfo
import com.wizard.wmb.core.agent.GithubSearchParser
import com.wizard.wmb.core.web.WebAccountIdentity
import com.wizard.wmb.core.web.WebAccountSite
import com.wizard.wmb.core.web.WebAccountSites
import com.wizard.wmb.core.web.WebAccountManager
import com.wizard.wmb.core.web.WebCookieJar
import com.wizard.wmb.core.web.WebLoginOutcome
import com.wizard.wmb.core.web.WebLoginReason
import com.wizard.wmb.core.agent.Checkpoints
import com.wizard.wmb.core.agent.ContainerFiles
import com.wizard.wmb.core.agent.ApkPackageNames
import com.wizard.wmb.core.agent.ContainerServiceSpec
import com.wizard.wmb.core.agent.ExperienceMemory
import com.wizard.wmb.core.agent.FileDiff
import com.wizard.wmb.core.agent.FileDiffResult
import com.wizard.wmb.core.agent.GitHubSearchPage
import com.wizard.wmb.core.agent.JobLogBuffer
import com.wizard.wmb.core.agent.LocalServiceClaimGuard
import com.wizard.wmb.core.agent.TodoItem
import com.wizard.wmb.core.agent.TodoList
import com.wizard.wmb.core.agent.rethrowIfCancellation
import com.wizard.wmb.core.agent.runCatchingCancellable
import com.wizard.wmb.core.agent.ContainerGlob
import com.wizard.wmb.core.agent.ContainerHttp
import com.wizard.wmb.core.agent.ContainerHttpResponse
import com.wizard.wmb.core.agent.ContainerPatch
import com.wizard.wmb.core.agent.MemoryDraft
import com.wizard.wmb.core.agent.MemoryRanking
import com.wizard.wmb.core.agent.MemoryScope
import com.wizard.wmb.core.agent.MemorySql
import com.wizard.wmb.core.agent.MemoryTierPolicy
import com.wizard.wmb.core.agent.SearchFailureClassifier
import com.wizard.wmb.core.agent.SearchProviderConfig
import com.wizard.wmb.core.agent.StructuredDataInspector
import com.wizard.wmb.core.agent.ScratchMemory
import com.wizard.wmb.core.agent.ScratchWorkspace
import com.wizard.wmb.core.agent.ShellOutputSupport
import com.wizard.wmb.core.agent.ArchiveExtractor
import com.wizard.wmb.core.agent.multimodal.AndroidFrameResult
import com.wizard.wmb.core.agent.multimodal.AndroidVideoSupport
import com.wizard.wmb.core.agent.video.FramePlanResult
import com.wizard.wmb.core.agent.video.SubtitleExtraction
import com.wizard.wmb.core.agent.video.VideoFramePlan
import com.wizard.wmb.core.agent.video.VideoFrameRecord
import com.wizard.wmb.core.agent.video.VideoFrameStore
import com.wizard.wmb.core.agent.video.VideoMetadata
import com.wizard.wmb.core.agent.video.VideoProbe
import com.wizard.wmb.core.agent.video.VideoView
import com.wizard.wmb.core.agent.AttachmentCompleteness
import com.wizard.wmb.core.agent.ConversationFiles
import com.wizard.wmb.core.agent.DocumentBodyExtractor
import com.wizard.wmb.core.agent.DocumentExtractResult
import com.wizard.wmb.core.agent.DocumentExtractView
import com.wizard.wmb.core.agent.AttachmentExtractor
import com.wizard.wmb.core.agent.AttachmentFiles
import com.wizard.wmb.core.agent.grounding.FetchError
import com.wizard.wmb.core.agent.grounding.FetchErrorClassifier
import com.wizard.wmb.core.agent.grounding.FetchedPage
import com.wizard.wmb.core.agent.grounding.FileKind
import com.wizard.wmb.core.agent.grounding.FileKindDetector
import com.wizard.wmb.core.agent.grounding.WebPageParser
import com.wizard.wmb.core.agent.AttachmentInbox
import com.wizard.wmb.core.agent.AttachmentResolver
import com.wizard.wmb.core.agent.ResolvedAttachment
import com.wizard.wmb.core.agent.AttachmentRecord
import com.wizard.wmb.core.agent.AttachmentStatus
import com.wizard.wmb.core.agent.AttachmentType
import com.wizard.wmb.core.agent.ShadowRef
import com.wizard.wmb.core.agent.SliceRecord
import com.wizard.wmb.core.agent.SliceStore
import com.wizard.wmb.core.agent.TurnRefs
import com.wizard.wmb.core.agent.asAttachmentRecord
import com.wizard.wmb.core.agent.MemoryRecord
import com.wizard.wmb.core.agent.multimodal.AndroidImageEncoder
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.ImageEncodingPolicy
import com.wizard.wmb.core.agent.multimodal.ImageSourceInfo
import com.wizard.wmb.core.agent.multimodal.MediaKind
import com.wizard.wmb.core.agent.multimodal.MediaMapping
import com.wizard.wmb.core.agent.multimodal.MediaTier
import com.wizard.wmb.core.agent.multimodal.PixelRect
import com.wizard.wmb.core.agent.multimodal.RegionEncodeResult
import com.wizard.wmb.core.agent.multimodal.SliceLedger
import com.wizard.wmb.core.agent.multimodal.SlicePlan
import com.wizard.wmb.core.agent.multimodal.VisionSupport
import com.wizard.wmb.core.agent.text.TextNormalizer
import com.wizard.wmb.core.agent.MemorySchemaReport
import com.wizard.wmb.core.agent.MemoryVector
import com.wizard.wmb.core.agent.ToolHost
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.ToolProgressReporter
import com.wizard.wmb.core.agent.ToolProgressUpdate
import com.wizard.wmb.core.agent.UrlGuard
import com.wizard.wmb.core.agent.WebSearchHit
import com.wizard.wmb.core.agent.WebSearchParser
import com.wizard.wmb.linux.ContainerProvision
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.linux.LinuxEnv
import com.wizard.wmb.linux.MemoryDbRuntime
import com.wizard.wmb.linux.WorkspaceContext
import com.wizard.wmb.linux.LinuxEvent
import com.wizard.wmb.linux.LinuxSession
import com.wizard.wmb.linux.runtime.ApkRouteDecision
import com.wizard.wmb.linux.runtime.EnginePreference
import com.wizard.wmb.linux.runtime.ExecEvent
import com.wizard.wmb.linux.runtime.ExecRequest
import com.wizard.wmb.linux.runtime.ExecSession
import com.wizard.wmb.linux.runtime.LinuxRuntimeHost
import com.wizard.wmb.linux.runtime.RuntimeEngine
import com.wizard.wmb.linux.runtime.RuntimeState
import com.wizard.wmb.linux.runtime.RuntimeToolRouting
import com.wizard.wmb.linux.runtime.VmCommandResult
import com.wizard.wmb.linux.runtime.engineFooter
import com.wizard.wmb.linux.runtime.runQemuCommand
import com.wizard.wmb.core.agent.WebPageExtractor
import com.wizard.wmb.core.agent.WebSearchOptimizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具宿主实现。
 *
 * 所有会访问容器资源的能力都交给本地 Linux 容器执行：文件读写与增删改查、
 * 命令、HTTP 与网页搜索、软件包安装和记忆库操作都在容器内完成；
 * 应用进程只做参数校验、命令构造和结果整理，不再使用宿主文件 API 或宿主 OkHttp 代替工具执行。
 */
class AgentToolHost(
    private val linux: LinuxEnv,
    private val appContext: Context,
    /** 历史消息中的附件引用；收件箱记录缺失时用于形成影子占位项 */
    private val shadowRefs: suspend (conversationId: String) -> List<ShadowRef> = { emptyList() },
    /** 多站点网页账号会话：加密 Cookie 容器与登录守卫 */
    private val webAccounts: WebAccountManager,
    /** 双引擎宿主：为空时所有工具保持原有 proot-rs 单引擎行为（单测与旧装配兼容） */
    private val runtime: LinuxRuntimeHost? = null,
) : ToolHost {

    /**
     * 当前轮尚未持久化的内存消息附件引用。
     *
     * 消息落盘发生在整轮结束之后，运行期间收件箱与历史消息都看不到本轮引用；这里按会话
     * 暂存本轮引用供工具链路解析。键为会话标识，只对绑定会话生效，避免跨会话串读。
     */
    @Volatile
    private var turnRefs: TurnRefs = TurnRefs("", emptyList())

    /** 绑定当前轮内存消息里的附件引用；会话标识为空时不写入，防止落到无归属上下文 */
    fun bindTurnRefs(conversationId: String, refs: List<ShadowRef>) {
        if (conversationId.isBlank()) return
        turnRefs = TurnRefs(conversationId, refs)
    }

    /** 记忆库常驻 PostgreSQL 运行时：复用同一条后台会话，空闲自动停止，连接失效自动重启 */
    private val memoryDb = MemoryDbRuntime(linux)

    /** 后台任务由宿主统一持有，切换对话或上下文压缩都不会打断 */
    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, BackgroundJob>()
    private val jobCounter = AtomicInteger(0)

    /** 单次输出最多带回多少字符，避免把上下文撑爆 */
    private val outputLimit = 8_000

    /** 搜索结果加上正文摘录后的输出上限，比普通工具略宽 */
    private val searchOutputLimit = 10_000

    /** 文件读取单页允许带回的字符数，按行截断并提示下一行 */
    private val readPageCharLimit = 12_000

    /** 目录与查找结果输出上限 */
    private val listingCharLimit = 12_000

    /** 容器命令列表缓存：同一容器短时间内不重复扫描，避免多次超时与结果波动 */
    @Volatile
    private var cachedContainerTools: ToolOutcome? = null

    @Volatile
    private var cachedContainerToolsAt = 0L

    /** 手动跟随重定向的回应码与次数上限 */
    private val redirectCodes = setOf(301, 302, 303, 307, 308)
    private val maxRedirects = 5

    /** WebView 登录页与容器 curl 共用同一 UA，避免两套会话被站点区别对待 */
    private val mobileUserAgent = WebAccountSites.BROWSER_USER_AGENT

    /** 网页搜索业务单独拆出，宿主只负责注入容器与 HTTP 能力 */
    private val webSearchHost = WebSearchHost(
        linux = linux,
        mobileUserAgent = mobileUserAgent,
        workspaceId = { currentWorkspaceId() },
        taskId = { currentTaskId() },
        resolvePins = { raw -> resolveCurlPins(raw) },
        fetchTextRetry = { url, headers, method, body, attempts, cookieJarPath ->
            fetchPublicTextRetry(url, headers, method, body, attempts, cookieJarPath)
        },
        webAccounts = webAccounts,
        prepareCookieJar = { siteId -> prepareWebCookieJar(siteId) },
    )

    override suspend fun listContainerTools(): ToolOutcome {
        val now = System.currentTimeMillis()
        cachedContainerTools?.let { cached ->
            if (now - cachedContainerToolsAt < 300_000L) return cached
        }
        // 固定命令，不拼接任何外部输入：先列 busybox 自带 applet，再补 PATH 里的可执行文件。
        // 用 shell 参数展开取文件名，避免为每个文件启动一次 basename 进程导致超时。
        val command = "{ busybox --list 2>/dev/null; " +
            "for d in /bin /sbin /usr/bin /usr/sbin /usr/local/bin /usr/local/sbin; do " +
            "[ -d \"\$d\" ] || continue; for f in \"\$d\"/*; do " +
            "[ -x \"\$f\" ] && [ ! -d \"\$f\" ] && printf '%s\\n' \"\${f##*/}\"; " +
            "done; done; } | sort -u"
        val result = linux.run(command, 20_000L)
        if (result.exitCode == -1) {
            return ToolOutcome("读取容器工具列表超时或被中断，已经获取的列表不完整；可以直接使用常见命令，或稍后再试。", true)
        }
        val names = result.output.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains(' ') && !it.startsWith("\"") }
            .distinct()
            .sorted()
        if (names.isEmpty()) {
            val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
            return ToolOutcome("获取容器工具列表失败：" + reason, true)
        }
        val header = "容器内可用工具（" + names.size + " 个）。提示：列表已获取，同一对话中不要再次调用 list_tools，" +
            "直接从已有工具开始任务；当前 rootfs 已预置 PHP 8.5/8.3、MariaDB、PostgreSQL、nginx、Python 3、Node.js、git、Composer 等运行时，" +
            "无需重复安装，实际是否可用以返回列表和 command -v 验证为准；确认单个命令是否存在可在 shell 里执行 command -v 名称。\n"
        val outcome = ToolOutcome((header + names.joinToString("  ")).take(outputLimit))
        cachedContainerTools = outcome
        cachedContainerToolsAt = now
        return outcome
    }

    override suspend fun runShell(command: String): ToolOutcome =
        runShellWithEngine(command, "auto")

    override suspend fun runShellWithEngine(command: String, engine: String): ToolOutcome {
        val preference = RuntimeToolRouting.parseEngine(engine)
        if (runtime != null && preference != EnginePreference.PROOT_RS) {
            val routeVm = preference == EnginePreference.QEMU_VM ||
                (preference == EnginePreference.AUTO && (
                    RuntimeToolRouting.shellRequiresVm(command) ||
                        (qemuReady() && RuntimeToolRouting.shellPrefersVmWhenReady(command))
                    ))
            if (routeVm) return withEngineFooter(runShellInVm(command), RuntimeEngine.QEMU_VM)
        }
        return withEngineFooter(runShellInProot(command), RuntimeEngine.PROOT_RS)
    }

    private fun withEngineFooter(outcome: ToolOutcome, engine: RuntimeEngine): ToolOutcome {
        if (outcome.output.contains("[执行引擎：")) return outcome
        return outcome.copy(output = outcome.output + engine.engineFooter())
    }

    /** 在 QEMU 虚拟机里执行命令并返回与极速模式一致的输出形态与截断策略 */
    private suspend fun runShellInVm(command: String): ToolOutcome {
        val reporter = currentCoroutineContext()[ToolProgressReporter]
        var result = execInVm(command, 120_000L).getOrElse { error ->
            return ToolOutcome(
                "虚拟机命令执行失败：" + (error.message ?: error.javaClass.simpleName) +
                    "\n提示：先在「Linux 环境」页确认虚拟机状态，再重试。",
                true,
            )
        }
        result.failure?.let { failure ->
            return ToolOutcome(
                "虚拟机命令执行失败：" + failure + if (result.output.isNotBlank()) "\n" + result.output.take(1_500) else "",
                true,
            )
        }
        var extraNote = ""
        val initialText = ShellOutputSupport.cleanShellOutput(result.output)
        val callsDbClient = Regex("(^|[\\s/|;(&])(mysql|mariadb)(\\s|$)").containsMatchIn(command)
        val is2002 = initialText.contains("ERROR 2002") ||
            (initialText.contains("Can't connect") && initialText.contains("sock") && initialText.contains("ERROR"))
        if (result.exitCode != 0 && callsDbClient && is2002) {
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 30, text = "检测到 MariaDB 未在监听，正在调用 OpenRC 拉起服务并重试…"))
            val recovered = withTimeoutOrNull(75_000L) { runApkServiceInVm("mariadb", reporter) }
            if (recovered != null && !recovered.isError) {
                val retried = execInVm(command, 120_000L).getOrNull()
                if (retried != null && retried.failure == null) {
                    result = retried
                    extraNote = if (retried.exitCode == 0) {
                        "\n（已由 OpenRC 启动 MariaDB 服务并重试成功）"
                    } else {
                        "\n（已由 OpenRC 拉起 MariaDB 服务，但重试命令仍失败：请检查 SQL 语法、库名或密码参数）"
                    }
                } else {
                    extraNote = "\n（已由 OpenRC 拉起 MariaDB 服务，但重试时虚拟机命令执行失败）"
                }
            } else {
                extraNote = "\n提示：虚拟机内 MariaDB 未在监听，自动拉起未成功。\n" +
                    "诊断：\n" + (recovered?.output?.take(800) ?: "自动拉起超时未完成") +
                    "\n建议：先单独调用 apk_tool(action='service', packages='mariadb')，再执行 SQL。"
            }
        }
        val cleanOutput = ShellOutputSupport.cleanShellOutput(result.output)
        recordShellHistory(command, result.exitCode, cleanOutput)
        val emptyBody = if (result.exitCode == 1) {
            "（没有输出；退出码 1 常见于 grep/pkill/test 等命令未匹配到目标或条件为假，不代表 shell 工具不存在或调用失败）"
        } else {
            "（没有输出）"
        }
        val body = cleanOutput.ifEmpty { emptyBody } + extraNote
        val prefix = if (result.exitCode == -1) {
            "命令超时或被中断（退出码 -1）；耗时或常驻任务请改用 job 工具后台运行。\n"
        } else {
            "退出码 " + result.exitCode + "\n"
        }
        val isTruncated = result.truncated || body.length > outputLimit
        val spillFile = if (isTruncated) spillToolOutput("shell", body) else null
        val spillPath = spillFile?.let { scratchContainerLogPath(it) }
        val clipped = clipToolBody(
            body = body,
            limit = outputLimit,
            captureTruncated = result.truncated,
            preferTail = result.exitCode != 0,
            hint = if (spillPath != null) {
                "捕获到的内容已自动保存到临时目录 $spillPath；请用 read_file、search_files 或 extract_data 分页/按字段查看，" +
                    "不要再次直接打印整段 HTML、JSON 或日志"
            } else {
                "请把完整输出重定向到临时目录 logs/ 下的文件，再用 extract_data、search_files、grep 或 read_file 分页读取"
            },
        )
        return ToolOutcome(output = prefix + clipped, isError = result.exitCode != 0)
    }

    private suspend fun runShellInProot(command: String): ToolOutcome {
        var result = linux.run(command, 120_000L)
        var extraNote = ""
        val initialText = ShellOutputSupport.cleanShellOutput(result.output)
        val callsDbClient = Regex("(^|[\\s/|;(&])(mysql|mariadb)(\\s|$)").containsMatchIn(command)
        val is2002 = initialText.contains("ERROR 2002") ||
            (initialText.contains("Can't connect") && initialText.contains("sock") && initialText.contains("ERROR"))
        if (result.exitCode != 0 && callsDbClient && is2002) {
            val reporter = currentCoroutineContext()[ToolProgressReporter]
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 10, text = "检测到 MariaDB 未在监听，正在自动拉起服务并重试…"))
            val recovered = withTimeoutOrNull(75_000L) { runApkService("mariadb", reporter) }
            if (recovered != null && !recovered.isError) {
                result = linux.run(command, 120_000L)
                extraNote = if (result.exitCode == 0) {
                    "\n（已自动启动/恢复 MariaDB 服务并重试成功）"
                } else {
                    "\n（已自动拉起 MariaDB 服务，但重试命令仍失败：请检查 SQL 语法、库名或密码参数）"
                }
            } else {
                extraNote = "\n提示：MariaDB 当前未在 /run/mysqld/mysqld.sock 监听。杀后台、重启或覆盖安装 App 后，之前用后台任务拉起的守护进程会退出，这是无 init 容器的正常现象。\n自动拉起诊断：\n" +
                    (recovered?.output?.take(800) ?: "自动拉起超时未完成") +
                    "\n建议：先单独调用 apk_tool(action='service', packages:'mariadb') 启动并验证数据库，再执行 SQL。"
            }
        } else if (result.exitCode != 0 && initialText.contains("/dev/stdin") &&
            (initialText.contains("no such file", ignoreCase = true) || initialText.contains("can't open"))
        ) {
            extraNote = "\n提示：本容器未挂载 /proc，/dev/stdin 不存在，shell 也没有 stdin 参数，重试同样写法还会失败。\n" +
                "正确做法：① 用 write_file 把 SQL/脚本写到临时文件（如 /tmp/init.sql），再执行 mysql -uroot < /tmp/init.sql；" +
                "② 或用 heredoc：mysql -uroot <<'SQL' 换行 SQL 内容 换行 SQL。若担心上一条语句非零退出影响后续，可单条执行或用 && 明确串联。"
        }
        if (result.exitCode != 0 && result.output.contains("No such file") && "/dev/stdin" !in initialText) {
            extraNote += "\n提示：shell 当前工作目录固定为 /root；若文件由 write_file 写入，请使用其返回的「容器内路径」绝对路径，或先 cd 到对应项目目录。"
        }
        val cleanOutput = ShellOutputSupport.cleanShellOutput(result.output)
        recordShellHistory(command, result.exitCode, cleanOutput)
        val emptyBody = if (result.exitCode == 1) {
            "（没有输出；退出码 1 常见于 grep/pkill/test 等命令未匹配到目标或条件为假，不代表 shell 工具不存在或调用失败）"
        } else {
            "（没有输出）"
        }
        val body = (cleanOutput.ifEmpty { emptyBody } + extraNote)
        val prefix = if (result.exitCode == -1) {
            "命令超时或被中断（退出码 -1）；耗时或常驻任务请改用 job 工具后台运行。\n"
        } else {
            "退出码 " + result.exitCode + "\n"
        }
        val isTruncated = result.truncated || body.length > outputLimit
        val spillFile = if (isTruncated) spillToolOutput("shell", body) else null
        val spillPath = spillFile?.let { scratchContainerLogPath(it) }
        val clipped = clipToolBody(
            body = body,
            limit = outputLimit,
            captureTruncated = result.truncated,
            preferTail = result.exitCode != 0,
            hint = if (spillPath != null) {
                "捕获到的内容已自动保存到临时目录 $spillPath；请用 read_file、search_files 或 extract_data 分页/按字段查看，" +
                    "不要再次直接打印整段 HTML、JSON 或日志"
            } else {
                "请把完整输出重定向到临时目录 logs/ 下的文件，再用 extract_data、search_files、grep 或 read_file 分页读取"
            },
        )
        return ToolOutcome(
            output = prefix + clipped,
            isError = result.exitCode != 0,
        )
    }

    /** 在 QEMU Guest 内执行非交互 shell 命令；必要时自动启动虚拟机 */
    private suspend fun execInVm(
        command: String,
        timeoutMs: Long,
        outputCharLimit: Int = 512_000,
        onChunk: (suspend (String) -> Unit)? = null,
    ): Result<VmCommandResult> {
        val host = runtime ?: return Result.failure(IllegalStateException("虚拟机运行时未接入当前工具宿主"))
        if (!qemuReady()) {
            currentCoroutineContext()[ToolProgressReporter]?.onProgress?.invoke(
                ToolProgressUpdate(percent = 5, text = "正在启动虚拟机并准备命令执行环境…"),
            )
        }
        return runQemuCommand(
            manager = host.manager,
            command = listOf("/bin/bash", "-lc", command),
            workspaceId = currentWorkspaceId(),
            timeoutMs = timeoutMs,
            outputCharLimit = outputCharLimit,
            onChunk = onChunk,
        )
    }

    private fun qemuReady(): Boolean = runtime?.qemu?.state?.value is RuntimeState.Ready

    override suspend fun readFile(path: String, offset: Int, limit: Int): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        val guest = ContainerFiles.resolveReadPath(cleaned)
            ?: return ToolOutcome(
                "路径不合法：" + cleaned + "。工作目录内的文件请传相对路径（相对容器 /root），" +
                    "容器系统文件请传以 / 开头的绝对路径。",
                true,
            )
        val startLine = offset.coerceIn(1, 1_000_000_000)
        val maxLines = limit.coerceIn(1, 500)
        val endLine = (startLine + maxLines - 1).coerceAtLeast(startLine)
        val result = linux.run(ContainerFiles.readRangeCommand(guest, startLine, endLine), 30_000L)
        if (result.exitCode != 0) {
            val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }.take(600)
            return ToolOutcome("读取失败：" + cleaned + "\n" + reason, true)
        }
        val outputLines = result.output.split('\n')
        val markerIndex = outputLines.indexOfFirst { it.startsWith("__WIZARD_TOTAL__") }
        if (markerIndex < 0) return ToolOutcome("读取失败：容器返回内容缺少行数信息", true)
        val total = outputLines[markerIndex].removePrefix("__WIZARD_TOTAL__").trim().toIntOrNull()
            ?: return ToolOutcome("读取失败：无法解析文件总行数", true)
        if (total == 0) return ToolOutcome("文件存在但内容为空：" + cleaned)
        if (startLine > total) {
            return ToolOutcome("offset=$startLine 超出文件总行数（共 $total 行），请把 offset 调到 1-$total。")
        }
        val contentLines = outputLines.drop(markerIndex + 1).let { lines ->
            if (lines.isNotEmpty() && lines.last().isEmpty()) lines.dropLast(1) else lines
        }
        val body = StringBuilder()
        var lastLine = startLine - 1
        var returned = 0
        for ((index, rawLine) in contentLines.withIndex()) {
            val lineNo = startLine + index
            if (lineNo > total) break
            val line = rawLine.removeSuffix("\r")
            val shown = if (line.length > 2000) line.take(2000) + " …（本行已截断）" else line
            val row = String.format(Locale.ROOT, "%4d| %s\n", lineNo, shown)
            if (returned > 0 && body.length + row.length > readPageCharLimit) break
            body.append(row)
            returned++
            lastLine = lineNo
        }
        if (returned == 0) {
            return ToolOutcome("读取失败：容器没有返回第 $startLine 行附近的内容", true)
        }
        val header = "文件：" + cleaned + "（共 " + total + " 行，显示第 " + startLine + "-" + lastLine + " 行）\n"
        val footer = if (lastLine < total) {
            "\n还有 " + (total - lastLine) + " 行未读，继续读取请传 offset=" + (lastLine + 1) + "，limit=" + maxLines
        } else {
            "\n已到文件末尾。"
        }
        return ToolOutcome(header + body.toString() + footer)
    }

    override suspend fun extractDataTool(
        path: String,
        action: String,
        key: String,
        script: String,
        offset: Int,
        limit: Int,
    ): ToolOutcome = withContext(Dispatchers.IO) {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return@withContext ToolOutcome("path 不能为空，请传工作区内文件路径。", true)
        val relative = when {
            cleaned == "/root" || cleaned == "/root/" -> return@withContext ToolOutcome("path 需要指向具体文件，不能是工作区根目录。", true)
            cleaned.startsWith("/root/") -> cleaned.removePrefix("/root/")
            cleaned.startsWith("/") -> return@withContext ToolOutcome(
                "extract_data 只读取工作区内的文件（相对 /root）；系统文件请用 read_file。",
                true,
            )
            else -> cleaned
        }
        val workDir = linux.workDir(currentWorkspaceId())
        val rootPath = workDir.canonicalFile.toPath()
        val file = runCatching { File(workDir, relative).canonicalFile }.getOrNull()
            ?: return@withContext ToolOutcome("路径不合法：$cleaned", true)
        if (file.toPath() == rootPath || !file.toPath().startsWith(rootPath)) {
            return@withContext ToolOutcome("路径不合法：$cleaned 超出当前工作区范围。", true)
        }
        if (!file.isFile) return@withContext ToolOutcome("文件不存在：$cleaned。请确认路径，或先用 list_dir / download_file 保存文件。", true)
        if (file.length() > StructuredDataInspector.MAX_FILE_BYTES) {
            val mb = String.format(Locale.US, "%.1f", file.length() / (1024.0 * 1024.0))
            return@withContext ToolOutcome(
                "文件过大（$mb MB），extract_data 最多读取 ${StructuredDataInspector.MAX_FILE_BYTES / (1024 * 1024)}MB；" +
                    "请用 shell 的 grep/python3 只在文件内提取需要的少量字段，并把结果写入小文件后再查看。",
                true,
            )
        }
        try {
            val bytes = file.readBytes()
            if (bytes.any { it == 0.toByte() }) {
                return@withContext ToolOutcome("文件是二进制内容，不能按 JSON/HTML 解析：$cleaned", true)
            }
            val text = String(bytes, Charsets.UTF_8)
            val (output, isError) = StructuredDataInspector.inspect(
                fileName = relative,
                content = text,
                action = action,
                key = key,
                script = script,
                offset = offset,
                limit = limit,
            )
            ToolOutcome(output, isError)
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            ToolOutcome("读取或解析文件失败：" + (error.message ?: "未知原因"), true)
        }
    }

    override suspend fun writeFile(path: String, content: String, append: Boolean): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        val guest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，写入只能操作容器工作目录 /root 下的路径。", true)
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > ContainerFiles.WRITE_MAX_BYTES) {
            return ToolOutcome(
                "写入内容过大（${bytes.size} 字节），单次最多 ${ContainerFiles.WRITE_MAX_BYTES} 字节；请分批写入或用 shell 处理。",
                true,
            )
        }
        for (command in ContainerFiles.writeCommands(guest, content, append)) {
            val result = linux.run(command, 30_000L)
            if (result.exitCode != 0) {
                val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
                return ToolOutcome("写入失败：" + cleaned + "\n" + reason.take(600), true)
            }
        }
        val mode = if (append) "追加" else "写入"
        return ToolOutcome(
            "已在容器内" + mode + " " + cleaned + "（容器内路径 " + guest + "，" + content.length + " 字符）",
        )
    }

    override suspend fun editFile(
        path: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean,
    ): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        if (oldText.isEmpty()) return ToolOutcome("old_text 不能为空", true)
        if (newText.toByteArray(Charsets.UTF_8).size > ContainerFiles.WRITE_MAX_BYTES) {
            return ToolOutcome("new_text 过大，超过单次写入上限；请改用 shell 或拆成多次编辑。", true)
        }
        val guest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，编辑只能操作容器工作目录 /root 下的文件。", true)
        val readResult = linux.run(ContainerFiles.editReadCommand(guest), 20_000L)
        if (readResult.exitCode != 0) {
            val reason = readResult.output.trim().ifEmpty { "退出码 " + readResult.exitCode }
            return ToolOutcome("读取待编辑文件失败：" + cleaned + "\n" + reason.take(600), true)
        }
        val bytes = runCatchingCancellable { Base64.getMimeDecoder().decode(readResult.output.trim()) }.getOrNull()
            ?: return ToolOutcome("待编辑文件内容无法解码，请确认它是 UTF-8 文本文件。", true)
        if (bytes.any { it == 0.toByte() }) {
            return ToolOutcome("待编辑文件包含二进制内容，edit_file 只能处理文本文件。", true)
        }
        val content = String(bytes, Charsets.UTF_8)
        if (!content.toByteArray(Charsets.UTF_8).contentEquals(bytes)) {
            return ToolOutcome("待编辑文件不是有效的 UTF-8 文本，edit_file 无法安全替换。", true)
        }
        val edit = ContainerFiles.applyEdit(content, oldText, newText, replaceAll)
        if (edit.error != null || edit.content == null) {
            return ToolOutcome(edit.error ?: "编辑失败", true)
        }
        val updatedBytes = edit.content.toByteArray(Charsets.UTF_8)
        if (updatedBytes.size > ContainerFiles.WRITE_MAX_BYTES) {
            return ToolOutcome("编辑后的文件过大（${updatedBytes.size} 字节），超过单次写入上限。", true)
        }
        for (command in ContainerFiles.writeCommands(guest, edit.content, append = false)) {
            val result = linux.run(command, 30_000L)
            if (result.exitCode != 0) {
                val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
                return ToolOutcome("保存编辑结果失败：" + cleaned + "\n" + reason.take(600), true)
            }
        }
        return ToolOutcome(
            "已在容器内编辑 " + cleaned + "：替换 " + edit.count + " 处（" +
                oldText.length + " 字符 → " + newText.length + " 字符）",
        )
    }

    override suspend fun listDir(
        path: String,
        recursive: Boolean,
        maxDepth: Int,
        limit: Int,
    ): ToolOutcome {
        val cleaned = path.trim().ifEmpty { "." }
        val guest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，目录操作只能位于容器工作目录 /root 内。", true)
        if (!recursive) {
            val result = linux.run(ContainerFiles.listCommand(guest), 20_000L)
            if (result.exitCode != 0) {
                val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
                return ToolOutcome("列出目录失败：" + cleaned + "\n" + reason.take(600), true)
            }
            return ToolOutcome(result.output.trim().ifEmpty { "目录为空：" + cleaned }.take(outputLimit))
        }
        if (!containerIsDirectory(guest)) {
            return ToolOutcome("目录不存在或不是目录：" + cleaned, true)
        }
        val depth = maxDepth.coerceIn(1, 20)
        val maxItems = limit.coerceIn(1, 1000)
        val result = linux.run(ContainerFiles.findStatCommand(guest, depth, "any", includeHidden = false), 30_000L)
        val stats = result.output.lines().mapNotNull { parseStatLine(it) }
        if (stats.isEmpty()) {
            val detail = result.output.trim()
            if (detail.isNotEmpty() && !detail.contains("Permission denied")) {
                return ToolOutcome("目录为空或没有可列出的条目：" + cleaned)
            }
            return ToolOutcome("目录为空或没有可列出的条目：" + cleaned)
        }
        val sorted = stats.sortedWith(compareBy({ displayWorkPath(it.path) }, { it.path }))
        val shown = sorted.take(maxItems)
        val builder = StringBuilder()
        builder.append("目录：").append(displayWorkPath(guest))
            .append("（递归深度 ").append(depth).append("，共 ").append(sorted.size).append(" 项")
        if (sorted.size > shown.size) builder.append("，显示前 ").append(shown.size).append(" 项")
        builder.append("）\n")
        for (entry in shown) {
            val relative = entry.path.removePrefix(guest).trimStart('/')
            if (relative.isEmpty()) continue
            val level = relative.count { it == '/' }
            val indent = "  ".repeat(level.coerceAtMost(depth))
            val name = relative.substringAfterLast('/')
            val isDir = entry.type.contains("directory", ignoreCase = true)
            val isLink = entry.type.contains("link", ignoreCase = true)
            val suffix = when {
                isDir -> "/"
                isLink -> "  [链接]"
                else -> "  (" + formatBytes(entry.size) + ")"
            }
            val line = indent + name + suffix + "\n"
            if (builder.length + line.length > listingCharLimit) {
                builder.append("…（输出已截断）\n")
                break
            }
            builder.append(line)
        }
        if (sorted.size > shown.size) {
            builder.append("…（还有 ").append(sorted.size - shown.size).append(" 项未显示，可缩小 path 或调大 limit）")
        }
        return ToolOutcome(builder.toString().trimEnd())
    }

    override suspend fun makeDir(path: String): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        val guest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，只能创建容器工作目录 /root 下的文件夹。", true)
        return runPathAction("创建文件夹失败：", "已创建文件夹：", cleaned, ContainerFiles.makeDirCommand(guest))
    }

    override suspend fun copyPath(source: String, destination: String, recursive: Boolean): ToolOutcome {
        val srcRaw = source.trim()
        val dstRaw = destination.trim()
        if (srcRaw.isEmpty() || dstRaw.isEmpty()) return ToolOutcome("源路径和目标路径都不能为空", true)
        val src = ContainerFiles.resolveWorkPath(srcRaw)
            ?: return ToolOutcome("源路径不合法：" + srcRaw + "，只能操作容器工作目录 /root 下的路径。", true)
        val dst = ContainerFiles.resolveWorkPath(dstRaw)
            ?: return ToolOutcome("目标路径不合法：" + dstRaw + "，只能操作容器工作目录 /root 下的路径。", true)
        if (src == ContainerFiles.HOME) {
            return ToolOutcome("不能直接复制整个工作目录 /root，请指定具体的文件或子目录。", true)
        }
        return runPathAction(
            "复制失败：",
            "已在容器内复制：" + srcRaw + " → " + dstRaw,
            srcRaw,
            ContainerFiles.copyCommand(src, dst, recursive),
        )
    }

    override suspend fun movePath(source: String, destination: String): ToolOutcome {
        val srcRaw = source.trim()
        val dstRaw = destination.trim()
        if (srcRaw.isEmpty() || dstRaw.isEmpty()) return ToolOutcome("源路径和目标路径都不能为空", true)
        val src = ContainerFiles.resolveWorkPath(srcRaw)
            ?: return ToolOutcome("源路径不合法：" + srcRaw + "，只能操作容器工作目录 /root 下的路径。", true)
        val dst = ContainerFiles.resolveWorkPath(dstRaw)
            ?: return ToolOutcome("目标路径不合法：" + dstRaw + "，只能操作容器工作目录 /root 下的路径。", true)
        if (src == ContainerFiles.HOME || dst == ContainerFiles.HOME) {
            return ToolOutcome("不能移动或覆盖整个工作目录 /root。", true)
        }
        return runPathAction(
            "移动失败：",
            "已在容器内移动：" + srcRaw + " → " + dstRaw,
            srcRaw,
            ContainerFiles.moveCommand(src, dst),
        )
    }

    override suspend fun deletePath(path: String, recursive: Boolean): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        val guest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，只能删除容器工作目录 /root 下的路径。", true)
        if (guest == ContainerFiles.HOME) {
            return ToolOutcome("不能删除容器工作目录 /root 本身。", true)
        }
        return runPathAction(
            "删除失败：",
            "已在容器内删除：" + cleaned,
            cleaned,
            ContainerFiles.deleteCommand(guest, recursive),
        )
    }

    private suspend fun runPathAction(
        failurePrefix: String,
        successText: String,
        label: String,
        command: String,
    ): ToolOutcome {
        val result = linux.run(command, 30_000L)
        if (result.exitCode != 0) {
            val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
            return ToolOutcome(failurePrefix + label + "\n" + reason.take(600), true)
        }
        return ToolOutcome(successText)
    }

    override suspend fun searchFiles(
        pattern: String,
        path: String,
        glob: String,
        regex: Boolean,
        ignoreCase: Boolean,
        includeHidden: Boolean,
        maxResults: Int,
    ): ToolOutcome {
        if (pattern.isBlank()) return ToolOutcome("搜索内容不能为空", true)
        if (pattern.length > 2000) return ToolOutcome("搜索内容过长，请控制在 2000 字符以内", true)
        if (pattern.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return ToolOutcome("搜索内容不能包含换行符或空字符", true)
        }
        if (regex) {
            val invalid = runCatchingCancellable { Regex(pattern) }.exceptionOrNull()
            if (invalid != null) return ToolOutcome("正则表达式不合法：" + (invalid.message ?: "语法错误"), true)
        }
        val cleanGlob = glob.trim()
        if (cleanGlob.length > 500 || cleanGlob.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return ToolOutcome("glob 不合法，请控制在 500 字符以内且不要包含换行", true)
        }
        val matcher = if (cleanGlob.isBlank()) {
            null
        } else {
            runCatchingCancellable { ContainerGlob.Matcher(cleanGlob) }.getOrNull()
                ?: return ToolOutcome("glob 不合法：" + cleanGlob, true)
        }
        val cleanedPath = path.trim().ifEmpty { "." }
        val guest = ContainerFiles.resolveWorkPath(cleanedPath)
            ?: return ToolOutcome("路径不合法：" + cleanedPath + "，内容搜索只能位于容器工作目录 /root 内。", true)
        if (!containerIsDirectory(guest)) {
            val isFile = linux.run("test -f " + ContainerFiles.quote(guest) + " && echo YES || echo NO", 15_000L).output.trim().endsWith("YES")
            return if (isFile) {
                ToolOutcome("路径是文件不是目录：" + displayWorkPath(guest) + "。请改用 read_file 直接读取该文件内容。", false)
            } else {
                ToolOutcome("目录尚不存在（首次 write_file 会自动创建父目录）：" + displayWorkPath(guest) + "。当前没有可搜索文件，请勿反复重试该路径。", false)
            }
        }
        val result = linux.run(ContainerFiles.findFilesCommand(guest, 30, includeHidden), 30_000L)
        val rawCandidates = result.output.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        val scanTruncated = rawCandidates.size > ContainerFiles.SCAN_CANDIDATE_LIMIT
        val candidates = rawCandidates.take(ContainerFiles.SCAN_CANDIDATE_LIMIT)
        val selected = candidates.filter { absolute ->
            val relative = absolute.removePrefix(guest).trimStart('/')
            if (relative.isEmpty()) return@filter false
            if (!includeHidden && relative.split('/').any { it.startsWith(".") }) return@filter false
            matcher == null || matcher.matches(relative)
        }
        if (selected.isEmpty()) {
            val hint = if (cleanGlob.isNotBlank()) "，请检查 glob 或 include_hidden" else ""
            return ToolOutcome("在 " + displayWorkPath(guest) + " 没有找到可搜索的文件" + hint + "。")
        }
        val cleanMax = maxResults.coerceIn(1, 200)
        val token = UUID.randomUUID().toString().take(12)
        val tempList = "/root/.cache/wizard-tools/search-list-" + token + ".bin"
        val payload = selected.joinToString("\u0000") + "\u0000"
        for (command in ContainerFiles.writeCommands(tempList, payload, append = false)) {
            val written = linux.run(command, 30_000L)
            if (written.exitCode != 0) {
                linux.run("/bin/rm -f -- " + ContainerFiles.quote(tempList), 10_000L)
                return ToolOutcome("准备搜索文件列表失败：" + written.output.trim().take(400), true)
            }
        }
        val output = try {
            val flags = buildString {
                append("-H -n -m 50")
                if (regex) append(" -E") else append(" -F")
                if (ignoreCase) append(" -i")
            }
            val scanLines = cleanMax + 1
            val command = "/usr/bin/xargs -0 -r /bin/grep $flags -e " + ContainerFiles.quote(pattern) +
                " -- < " + ContainerFiles.quote(tempList) + " 2>/dev/null | /usr/bin/head -n $scanLines"
            linux.run(command, 60_000L).output
        } finally {
            linux.run("/bin/rm -f -- " + ContainerFiles.quote(tempList), 10_000L)
        }
        val sortedSelected = selected.sortedByDescending { it.length }
        val matches = mutableListOf<String>()
        var truncated = false
        for (rawLine in output.lines()) {
            val line = rawLine.removeSuffix("\r")
            if (line.isEmpty()) continue
            val absolute = sortedSelected.firstOrNull { line.startsWith(it + ":") } ?: continue
            val rest = line.substring(absolute.length + 1)
            val colon = rest.indexOf(':')
            if (colon <= 0) continue
            val lineNo = rest.substring(0, colon).toIntOrNull() ?: continue
            val content = rest.substring(colon + 1).let { if (it.length > 260) it.take(260) + " …" else it }
            if (matches.size >= cleanMax) {
                truncated = true
                break
            }
            matches += displayWorkPath(absolute) + ":" + lineNo + ": " + content
        }
        if (matches.isEmpty()) {
            val filter = if (cleanGlob.isNotBlank()) "（glob=$cleanGlob）" else ""
            return ToolOutcome("在 " + displayWorkPath(guest) + " 没有找到与「$pattern」匹配的内容$filter。")
        }
        val label = (if (regex) "正则" else "固定文本") + (if (ignoreCase) "，忽略大小写" else "")
        val builder = StringBuilder()
        builder.append("在容器内搜索「").append(pattern).append("」（").append(label).append("）")
            .append("找到 ").append(matches.size).append(if (truncated) "+" else "").append(" 处匹配：\n\n")
        for (line in matches) {
            if (builder.length + line.length + 1 > searchOutputLimit) {
                builder.append("…（结果较多已截断，请用 glob 缩小范围或调小 max_results）")
                break
            }
            builder.append(line).append('\n')
        }
        if (scanTruncated) {
            builder.append("\n提示：目录内文件超过 ").append(ContainerFiles.SCAN_CANDIDATE_LIMIT)
                .append(" 个，只扫描了前一部分，请缩小 path。")
        } else if (truncated) {
            builder.append("\n命中结果较多，可调大 max_results 或用 glob 限定文件。")
        }
        return ToolOutcome(builder.toString().trimEnd())
    }

    override suspend fun findFiles(
        pattern: String,
        path: String,
        type: String,
        maxDepth: Int,
        includeHidden: Boolean,
        maxResults: Int,
    ): ToolOutcome {
        val cleanPattern = pattern.trim()
        if (cleanPattern.isEmpty()) return ToolOutcome("pattern 不能为空，例如 *.kt 或 **/*.json", true)
        if (cleanPattern.length > 500 || cleanPattern.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return ToolOutcome("pattern 不合法，请控制在 500 字符以内且不要包含换行", true)
        }
        val matcher = runCatchingCancellable { ContainerGlob.Matcher(cleanPattern) }.getOrNull()
            ?: return ToolOutcome("pattern 不合法：" + cleanPattern, true)
        val cleanedPath = path.trim().ifEmpty { "." }
        val guest = ContainerFiles.resolveWorkPath(cleanedPath)
            ?: return ToolOutcome("路径不合法：" + cleanedPath + "，文件查找只能位于容器工作目录 /root 内。", true)
        if (!containerIsDirectory(guest)) {
            return ToolOutcome("查找路径不存在或不是目录：" + cleanedPath, true)
        }
        val cleanType = when (type.trim().lowercase(Locale.ROOT)) {
            "", "file", "f", "文件" -> "file"
            "dir", "directory", "d", "目录" -> "dir"
            "any", "all", "任意" -> "any"
            else -> return ToolOutcome("type 只能是 file、dir 或 any", true)
        }
        val depth = maxDepth.coerceIn(1, 30)
        val cleanMax = maxResults.coerceIn(1, 200)
        val result = linux.run(ContainerFiles.findStatCommand(guest, depth, cleanType, includeHidden), 30_000L)
        val raw = result.output.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        val scanTruncated = raw.size > ContainerFiles.SCAN_CANDIDATE_LIMIT
        val entries = raw.take(ContainerFiles.SCAN_CANDIDATE_LIMIT).mapNotNull { parseStatLine(it) }
            .filter { entry ->
                val relative = entry.path.removePrefix(guest).trimStart('/')
                if (relative.isEmpty()) return@filter false
                if (!includeHidden && relative.split('/').any { it.startsWith(".") }) return@filter false
                matcher.matches(relative)
            }
            .sortedWith(compareByDescending<StatEntry> { it.mtime }.thenBy { displayWorkPath(it.path) })
        val shown = entries.take(cleanMax)
        val typeLabel = when (cleanType) {
            "file" -> "文件"
            "dir" -> "目录"
            else -> "文件或目录"
        }
        if (entries.isEmpty()) {
            val hiddenHint = if (includeHidden) "" else "；隐藏文件默认跳过，可设 include_hidden=true"
            return ToolOutcome("在 " + displayWorkPath(guest) + " 没有找到匹配「$cleanPattern」的$typeLabel（深度 $depth$hiddenHint）。")
        }
        val builder = StringBuilder()
        builder.append("在容器内找到 ").append(entries.size).append(" 个匹配「").append(cleanPattern).append("」的")
            .append(typeLabel).append("（路径 ").append(displayWorkPath(guest)).append("，按修改时间从新到旧）：\n\n")
        var listed = 0
        for (entry in shown) {
            val kind = when {
                entry.type.contains("directory", ignoreCase = true) -> "[目录]"
                entry.type.contains("link", ignoreCase = true) -> "[链接]"
                else -> "[文件]"
            }
            val row = kind + " " + displayWorkPath(entry.path) + "  " + formatBytes(entry.size) + "  " + formatTime(entry.mtime) + "\n"
            if (builder.length + row.length > listingCharLimit) break
            builder.append(row)
            listed++
        }
        val cut = listed < entries.size || scanTruncated
        if (cut) {
            builder.append("\n结果已截断（显示 ").append(listed).append(" / ").append(entries.size)
                .append(" 项），可以缩小 path、缩小 max_depth 或换更精确的 pattern。")
        }
        return ToolOutcome(builder.toString().trimEnd())
    }

    override suspend fun statPath(path: String): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        val guest = ContainerFiles.resolveReadPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，请传容器 /root 内路径或以 / 开头的系统路径。", true)
        val result = linux.run(ContainerFiles.statCommand(guest), 20_000L)
        if (result.exitCode != 0) {
            val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
            return ToolOutcome("查看路径信息失败：" + cleaned + "\n" + reason.take(600), true)
        }
        val line = result.output.lines().firstOrNull { it.isNotBlank() } ?: return ToolOutcome("查看路径信息失败：没有返回结果", true)
        val parts = line.split("|", limit = 5)
        if (parts.size < 5) return ToolOutcome("查看路径信息失败：无法解析结果", true)
        val type = parts[0]
        val size = parts[1].toLongOrNull() ?: 0L
        val mtime = parts[2].toLongOrNull() ?: 0L
        val mode = parts[3]
        val nameInfo = parts[4]
        val typeLabel = translateFileType(type)
        val linkLine = if (type.contains("link", ignoreCase = true)) "\n软链接：" + nameInfo else ""
        return ToolOutcome(
            "路径：" + cleaned +
                "\n类型：" + typeLabel +
                "\n大小：" + size + " 字节（" + formatBytes(size) + "）" +
                "\n权限：" + mode +
                "\n修改时间：" + formatTime(mtime) +
                linkLine,
        )
    }

    override suspend fun applyPatch(patch: String): ToolOutcome {
        val parsed = ContainerPatch.parse(patch)
        if (parsed.error != null) return ToolOutcome("补丁解析失败：" + parsed.error, true)
        val original = linkedMapOf<String, String?>()
        val overlay = linkedMapOf<String, String?>()
        val summaries = mutableListOf<String>()

        suspend fun current(guest: String): PatchRead {
            if (overlay.containsKey(guest)) {
                val value = overlay[guest]
                return PatchRead(true, value != null, value, null)
            }
            val loaded = readPatchFile(guest)
            if (loaded.ok && !original.containsKey(guest)) original[guest] = if (loaded.exists) loaded.content else null
            return loaded
        }

        for (op in parsed.ops) {
            when (op) {
                is com.wizard.wmb.core.agent.FilePatchOp.Add -> {
                    val guest = ContainerFiles.resolveWorkPath(op.rawPath)
                        ?: return ToolOutcome("补丁路径不合法：" + op.rawPath + "，只能操作容器 /root 下的路径。", true)
                    if (guest == ContainerFiles.HOME) return ToolOutcome("补丁不能把文件写到 /root 本身", true)
                    val exists = if (overlay.containsKey(guest)) {
                        overlay[guest] != null
                    } else {
                        containerPathKind(guest) != "N"
                    }
                    if (exists) return ToolOutcome("新增失败：路径已存在（" + displayWorkPath(guest) + "）", true)
                    if (!original.containsKey(guest)) original[guest] = null
                    overlay[guest] = op.content
                    summaries += "新增 " + displayWorkPath(guest)
                }
                is com.wizard.wmb.core.agent.FilePatchOp.Delete -> {
                    val guest = ContainerFiles.resolveWorkPath(op.rawPath)
                        ?: return ToolOutcome("补丁路径不合法：" + op.rawPath + "，只能操作容器 /root 下的路径。", true)
                    if (guest == ContainerFiles.HOME) return ToolOutcome("补丁不能删除 /root 本身", true)
                    val exists = if (overlay.containsKey(guest)) {
                        overlay[guest] != null
                    } else {
                        when (val kind = containerPathKind(guest)) {
                            "F", "L" -> {
                                original[guest] = ""
                                true
                            }
                            "N" -> false
                            else -> return ToolOutcome("删除失败：路径不是普通文件（" + displayWorkPath(guest) + "）", true)
                        }
                    }
                    if (!exists) return ToolOutcome("删除失败：文件不存在（" + displayWorkPath(guest) + "）", true)
                    overlay[guest] = null
                    summaries += "删除 " + displayWorkPath(guest)
                }
                is com.wizard.wmb.core.agent.FilePatchOp.Update -> {
                    val guest = ContainerFiles.resolveWorkPath(op.rawPath)
                        ?: return ToolOutcome("补丁路径不合法：" + op.rawPath + "，只能操作容器 /root 下的路径。", true)
                    if (guest == ContainerFiles.HOME) return ToolOutcome("补丁不能修改 /root 本身", true)
                    val cur = current(guest)
                    if (!cur.ok) return ToolOutcome("读取待修改文件失败：" + displayWorkPath(guest) + "：" + (cur.error ?: "未知原因"), true)
                    if (!cur.exists) return ToolOutcome("修改失败：文件不存在（" + displayWorkPath(guest) + "）", true)
                    val source = cur.content ?: ""
                    var moveGuest: String? = null
                    if (!op.moveTo.isNullOrBlank()) {
                        val target = ContainerFiles.resolveWorkPath(op.moveTo)
                            ?: return ToolOutcome("移动目标路径不合法：" + op.moveTo, true)
                        if (target == ContainerFiles.HOME) return ToolOutcome("补丁不能移动到 /root 本身", true)
                        if (target != guest) {
                            val destKind = if (overlay.containsKey(target)) {
                                if (overlay[target] != null) "F" else "N"
                            } else {
                                containerPathKind(target)
                            }
                            if (destKind != "N") return ToolOutcome("移动失败：目标已存在（" + displayWorkPath(target) + "）", true)
                            moveGuest = target
                        }
                    }
                    val applied = ContainerPatch.applyUpdate(source, op)
                    if (applied.error != null) {
                        return ToolOutcome("补丁应用失败：" + displayWorkPath(guest) + "：" + applied.error, true)
                    }
                    val updated = applied.content ?: ""
                    if (updated.toByteArray(Charsets.UTF_8).size > ContainerFiles.WRITE_MAX_BYTES) {
                        return ToolOutcome("修改后文件过大，超过单次写入上限：" + displayWorkPath(guest), true)
                    }
                    if (moveGuest == null) {
                        overlay[guest] = updated
                        summaries += (if (op.hunks.isEmpty()) "保持 " else "修改 ") + displayWorkPath(guest)
                    } else {
                        if (!original.containsKey(moveGuest)) {
                            val destCur = current(moveGuest)
                            if (!destCur.ok) return ToolOutcome("读取移动目标失败：" + (destCur.error ?: "未知原因"), true)
                        }
                        overlay[guest] = null
                        overlay[moveGuest] = updated
                        summaries += "移动 " + displayWorkPath(guest) + " → " + displayWorkPath(moveGuest)
                    }
                }
            }
        }
        val paths = linkedSetOf<String>().apply {
            addAll(original.keys)
            addAll(overlay.keys)
        }
        for (path in paths) {
            val before = original[path]
            val after = if (overlay.containsKey(path)) overlay[path] else before
            if (after != null && after != before) {
                for (command in ContainerFiles.writeCommands(path, after, append = false)) {
                    val written = linux.run(command, 30_000L)
                    if (written.exitCode != 0) {
                        return ToolOutcome("写入失败：" + displayWorkPath(path) + "：" + written.output.trim().take(400), true)
                    }
                }
            }
        }
        for (path in paths) {
            val before = original[path]
            val after = if (overlay.containsKey(path)) overlay[path] else before
            if (before != null && after == null) {
                val removed = linux.run(ContainerFiles.deleteCommand(path, recursive = false), 20_000L)
                if (removed.exitCode != 0) {
                    return ToolOutcome("删除失败：" + displayWorkPath(path) + "：" + removed.output.trim().take(400), true)
                }
            }
        }
        return ToolOutcome("已在容器内应用补丁（" + summaries.size + " 项操作）：\n" + summaries.joinToString("\n"))
    }

    override suspend fun chmodPath(path: String, mode: String, recursive: Boolean): ToolOutcome {
        val cleaned = path.trim()
        if (cleaned.isEmpty()) return ToolOutcome("路径不能为空", true)
        val guest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：" + cleaned + "，只能操作容器工作目录 /root 下的路径。", true)
        if (guest == ContainerFiles.HOME) return ToolOutcome("不能修改 /root 本身的权限", true)
        val cleanMode = mode.trim()
        if (!ContainerFiles.isValidChmodMode(cleanMode)) {
            return ToolOutcome("权限模式不合法：$mode，请填写 755、644 或 u+x 这类模式。", true)
        }
        val result = linux.run(ContainerFiles.chmodCommand(guest, cleanMode, recursive), 20_000L)
        if (result.exitCode != 0) {
            val reason = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
            return ToolOutcome("修改权限失败：" + displayWorkPath(guest) + "\n" + reason.take(600), true)
        }
        val extra = if (recursive) "（递归）" else ""
        return ToolOutcome("已在容器内修改权限：" + displayWorkPath(guest) + " → " + cleanMode + extra)
    }

    override suspend fun downloadFile(url: String, path: String, overwrite: Boolean): ToolOutcome {
        val cleanedUrl = url.trim()
        val initial = parseHttpUri(cleanedUrl) ?: return ToolOutcome("下载地址不合法：" + url, true)
        if (!isAllowedHttpUri(initial)) return ToolOutcome("不允许访问本机或内网地址：" + (initial.host ?: url), true)
        val cleanedPath = path.trim()
        if (cleanedPath.isEmpty()) return ToolOutcome("保存路径不能为空", true)
        val dest = ContainerFiles.resolveWorkPath(cleanedPath)
            ?: return ToolOutcome("路径不合法：" + cleanedPath + "，只能保存到容器工作目录 /root 下。", true)
        if (dest == ContainerFiles.HOME) return ToolOutcome("保存路径不能是 /root 本身", true)
        val destQ = ContainerFiles.quote(dest)
        val existsCheck = linux.run(
            "if [ -e $destQ ] || [ -L $destQ ]; then echo __WIZARD_EXISTS__; else echo __WIZARD_FREE__; fi",
            10_000L,
        )
        if (existsCheck.output.contains("__WIZARD_EXISTS__") && !overwrite) {
            return ToolOutcome("目标文件已存在：" + displayWorkPath(dest) + "；如需覆盖请传 overwrite=true。", true)
        }
        if (!linux.ensureCurl()) return ToolOutcome("容器内缺少 curl 且安装失败，无法下载文件。", true)
        val tempDir = "/tmp/wizard-dl-" + UUID.randomUUID().toString().take(12)
        val bodyFile = tempDir + "/body"
        val headerFile = tempDir + "/headers"
        val errorFile = tempDir + "/error"
        linux.run("/bin/mkdir -p -- " + ContainerFiles.quote(tempDir), 10_000L)
        try {
            var current = initial
            var hops = 0
            var finalStatus = 0
            while (true) {
                val addresses = try {
                    resolvePublicAddresses(current)
                } catch (error: Throwable) {
                    error.rethrowIfCancellation()
                    return ToolOutcome("下载失败：" + (error.message ?: "目标地址不在允许范围"), true)
                }
                val resolveArg = UrlGuard.curlResolveArg(current, addresses)
                val resolvePart = if (resolveArg == null) "" else "--resolve " + ContainerFiles.quote(resolveArg) + " "
                val command = "code=\$(/usr/bin/curl -sS --max-time 60 --proto '=http,https' --max-redirs 0 --max-filesize " + ContainerFiles.DOWNLOAD_MAX_BYTES +
                    " " + resolvePart +
                    " -A " + ContainerFiles.quote(mobileUserAgent) +
                    " -o " + ContainerFiles.quote(bodyFile) +
                    " -D " + ContainerFiles.quote(headerFile) +
                    " -w '%{http_code}' -- " + ContainerFiles.quote(current.toString()) +
                    " 2>" + ContainerFiles.quote(errorFile) + "); rc=\$?; " +
                    "if [ \$rc -ne 0 ]; then echo '__WIZARD_DL_ERROR__'; /bin/cat " + ContainerFiles.quote(errorFile) + "; exit 1; fi; " +
                    "printf '__WIZARD_DL_CODE__%s\\n' \"\$code\"; /bin/cat " + ContainerFiles.quote(headerFile)
                val result = linux.run(command, 90_000L)
                if (result.exitCode != 0 || result.output.contains("__WIZARD_DL_ERROR__")) {
                    val detail = result.output.replace("__WIZARD_DL_ERROR__", "").trim().take(500)
                    return ToolOutcome("下载失败：" + (detail.ifEmpty { "curl 退出码 " + result.exitCode }), true)
                }
                val lines = result.output.replace("\r\n", "\n").split('\n')
                val statusLine = lines.firstOrNull { it.startsWith("__WIZARD_DL_CODE__") }
                    ?: return ToolOutcome("下载失败：容器没有返回 HTTP 状态码", true)
                val status = statusLine.removePrefix("__WIZARD_DL_CODE__").trim().toIntOrNull()
                    ?: return ToolOutcome("下载失败：无法解析 HTTP 状态码", true)
                finalStatus = status
                if (status in 200..299) break
                if (status in redirectCodes) {
                    if (hops >= maxRedirects) return ToolOutcome("下载失败：重定向次数过多", true)
                    val headerText = lines.dropWhile { !it.startsWith("__WIZARD_DL_CODE__") }.drop(1).joinToString("\n")
                    val location = Regex("(?im)^location:\\s*(.+?)\\s*$").findAll(headerText)
                        .map { it.groupValues[1] }.lastOrNull()
                        ?: return ToolOutcome("下载失败：HTTP $status 没有 Location 响应头", true)
                    val next = runCatchingCancellable { current.resolve(location) }.getOrNull()
                        ?: return ToolOutcome("下载失败：重定向地址无效", true)
                    if (!isAllowedHttpUri(next)) return ToolOutcome("下载失败：重定向目标不在允许范围（" + (next.host ?: "无效地址") + "）", true)
                    current = next
                    hops++
                    continue
                }
                return ToolOutcome("下载失败：HTTP $status", true)
            }
            val moveCommand = "if [ ! -f " + ContainerFiles.quote(bodyFile) + " ]; then echo '__WIZARD_NO_BODY__'; exit 1; fi; " +
                "/bin/mkdir -p -- " + ContainerFiles.quote(ContainerFiles.parentPath(dest)) + " && " +
                (if (!overwrite) {
                    "if [ -e $destQ ] || [ -L $destQ ]; then echo '__WIZARD_EXISTS__'; exit 2; fi; "
                } else {
                    ""
                }) +
                "/bin/mv -f -- " + ContainerFiles.quote(bodyFile) + " " + destQ + " && /usr/bin/wc -c < " + destQ
            val moved = linux.run(moveCommand, 30_000L)
            if (moved.exitCode != 0) {
                val detail = moved.output.trim().take(400)
                return ToolOutcome("保存下载文件失败：" + detail, true)
            }
            val size = moved.output.lines().lastOrNull { it.trim().toLongOrNull() != null }?.trim()?.toLongOrNull() ?: 0L
            val redirectNote = if (hops > 0) "\n最终地址：" + current else ""
            return ToolOutcome(
                "已在容器内下载文件：" + displayWorkPath(dest) + "（HTTP $finalStatus，" + formatBytes(size) + "）" + redirectNote,
            )
        } finally {
            linux.run("/bin/rm -rf -- " + ContainerFiles.quote(tempDir), 10_000L)
        }
    }

    override suspend fun httpRequest(
        url: String,
        method: String,
        body: String?,
        headers: Map<String, String>,
    ): ToolOutcome {
        val verb = method.trim().uppercase(Locale.ROOT)
        if (verb != "GET" && verb != "POST") {
            return ToolOutcome("只允许 GET 或 POST：" + verb, true)
        }
        ContainerHttp.validateHeaders(headers)?.let { return ToolOutcome(it, true) }
        val bodySize = body?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (bodySize > ContainerHttp.MAX_REQUEST_BODY_BYTES) {
            return ToolOutcome(
                "请求正文过大（" + bodySize + " 字节），单次最多 " + ContainerHttp.MAX_REQUEST_BODY_BYTES + " 字节。",
                true,
            )
        }
        var current = parseHttpUri(url)
            ?: return ToolOutcome("地址不合法：" + url, true)
        if (!isAllowedHttpUri(current)) {
            return ToolOutcome("不允许访问本机或内网地址：" + (current.host ?: url), true)
        }
        var currentMethod = verb
        var currentBody = body
        var hops = 0
        while (true) {
            val addresses = try {
                resolvePublicAddresses(current)
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                return ToolOutcome("请求失败：" + (error.message ?: "目标地址不在允许范围"), true)
            }
            val (response, error) = containerHttpOnce(current.toString(), currentMethod, currentBody, headers, addresses)
            if (response == null) {
                return ToolOutcome("请求失败：" + error.ifEmpty { "未知原因" }, true)
            }
            val location = response.location
            if (response.status in redirectCodes && !location.isNullOrBlank()) {
                if (hops >= maxRedirects) return ToolOutcome("重定向次数过多", true)
                val next = runCatchingCancellable { current.resolve(location.trim()) }.getOrNull()
                if (next == null || !isAllowedHttpUri(next)) {
                    return ToolOutcome("重定向目标不在允许范围：" + (next?.host ?: "无效地址"), true)
                }
                if (response.status == 303 || (response.status in 301..302 && currentMethod == "POST")) {
                    currentMethod = "GET"
                    currentBody = null
                }
                current = next
                hops++
                continue
            }
            val httpBody = response.body
            val httpSpill = if (httpBody.length > outputLimit) spillToolOutput("http", httpBody) else null
            val httpHint = if (httpSpill != null) {
                "响应内容已自动保存到临时目录 " + scratchContainerLogPath(httpSpill) +
                    "；请用 extract_data 按字段提取或 search_files/read_file 分页查看"
            } else {
                "HTTP 响应过大；请用 download_file 或 shell 的 curl -o 保存到临时目录文件，再用 extract_data 按字段提取"
            }
            return ToolOutcome(
                "HTTP " + response.status + "\n" + clipToolBody(
                    body = httpBody,
                    limit = outputLimit,
                    hint = httpHint,
                ),
                response.status !in 200..299,
            )
        }
    }

    /** 在容器里执行一次 HTTP 请求并解析结果；重定向由上层逐跳校验 */
    private suspend fun containerHttpOnce(
        url: String,
        method: String,
        body: String?,
        headers: Map<String, String>,
        pinnedAddresses: List<InetAddress>,
        cookieJarPath: String? = null,
    ): Pair<ContainerHttpResponse?, String> {
        if (!linux.ensureCurl()) return null to "容器内缺少 curl 且安装失败，无法校验目标地址"
        val script = runCatching {
            ContainerHttp.buildCommand(url, method, body, headers, pinnedAddresses, cookieJarPath)
        }.getOrElse { error -> return null to (error.message ?: "请求命令构造失败") }
        val result = linux.run(script, 60_000L)
        val parsed = ContainerHttp.parseOutput(result.output)
        if (parsed != null) return parsed to ""
        val detail = result.output.replace("__WIZARD_ERROR__", "").trim()
            .ifEmpty { "退出码 " + result.exitCode }
        return null to detail.take(800)
    }

    private fun parseHttpUri(value: String): URI? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it == '\u0000' || it == '\n' || it == '\r' }) return null
        val uri = runCatchingCancellable { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    private fun isAllowedHttpUri(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        if (UrlGuard.isBlockedHostName(host)) return false
        return !UrlGuard.isBlockedLiteralHost(host)
    }

    /**
     * 解析并校验目标地址：IP 字面量直接判定；域名走容器内 DoH（按 IP 固定解析服务），
     * 再要求全部解析结果都是公网单播地址。解析失败或结果含内网地址时抛出异常。
     */
    private suspend fun resolvePublicAddresses(uri: URI): List<InetAddress> {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") throw IllegalArgumentException("地址不合法")
        val host = uri.host ?: throw IllegalArgumentException("地址不合法")
        if (UrlGuard.isBlockedHostName(host)) {
            throw IllegalArgumentException("不允许访问本机或内网地址：" + host)
        }
        val normalized = host.trim().trimEnd('.').removeSurrounding("[", "]")
        val literal = UrlGuard.parseLiteralHost(normalized)
        if (literal != null) {
            if (!UrlGuard.isPublicAddress(literal)) {
                throw IllegalArgumentException("不允许访问本机或内网地址：" + host)
            }
            return listOf(literal)
        }
        if (normalized.isEmpty() || normalized.contains(':') || normalized.length > 253 ||
            normalized.any { it.code > 127 || it.isWhitespace() }
        ) {
            throw IllegalArgumentException("域名不合法：" + host)
        }
        val addresses = resolveHostViaDoH(normalized)
        if (UrlGuard.isBlockedResolved(addresses)) {
            throw IllegalArgumentException("域名解析到本机、内网或保留地址：" + host)
        }
        return addresses
    }

    /**
     * 在容器里通过固定 IP 的 DoH 服务解析域名，绕开 VPN fake-ip，避免解析结果被误判或绕过。
     * A 记录为空时再查 AAAA；所有线路都失败时失败关闭，绝不退回系统解析。
     */
    private suspend fun resolveHostViaDoH(host: String): List<InetAddress> {
        if (!linux.ensureCurl()) throw IllegalStateException("容器内缺少 curl，无法校验域名解析结果")
        val encoded = runCatching { URLEncoder.encode(host, "UTF-8") }
            .getOrElse { throw IllegalArgumentException("域名不合法：" + host) }
        val endpoints = listOf(
            Triple("dns.alidns.com", "223.5.5.5", "https://dns.alidns.com/dns-query"),
            Triple("dns.alidns.com", "223.6.6.6", "https://dns.alidns.com/dns-query"),
            Triple("doh.pub", "1.12.12.12", "https://doh.pub/dns-query"),
            Triple("doh.pub", "120.53.53.53", "https://doh.pub/dns-query"),
        )
        var lastReason = "无解析结果"
        for (recordType in listOf(1, 28)) {
            for ((endpointHost, endpointIp, endpointUrl) in endpoints) {
                val query = endpointUrl + "?name=" + encoded + "&type=" + if (recordType == 1) "A" else "AAAA"
                val command = "/usr/bin/curl -sS --connect-timeout 6 --max-time 12 --proto '=https' --resolve " +
                    ContainerFiles.quote("$endpointHost:443:$endpointIp") +
                    " -H 'accept: application/dns-json' " + ContainerFiles.quote(query)
                val result = linux.run(command, 20_000L)
                if (result.exitCode != 0) {
                    lastReason = result.output.trim().take(160).ifEmpty { "curl 退出码 " + result.exitCode }
                    continue
                }
                val parsed = UrlGuard.parseDoHJson(result.output, recordType) ?: continue
                if (parsed.status != 0) {
                    lastReason = "DNS 状态 " + parsed.status
                    if (parsed.status == 3) throw IllegalArgumentException("域名不存在：" + host)
                    continue
                }
                if (parsed.addresses.isNotEmpty()) return parsed.addresses
                // 该线路返回成功但没有对应类型记录，换 AAAA 类型继续查
                break
            }
        }
        throw IllegalStateException("无法解析目标域名：" + host + "（" + lastReason + "）")
    }

    /** 校验目标 URL 并返回 curl --resolve 参数片段；IP 字面量无需固定解析结果 */
    private suspend fun resolveCurlPins(raw: String): List<String> {
        val uri = parseHttpUri(raw) ?: throw IllegalArgumentException("地址不合法")
        val addresses = resolvePublicAddresses(uri)
        val arg = UrlGuard.curlResolveArg(uri, addresses) ?: return emptyList()
        return listOf("--resolve", ContainerFiles.quote(arg))
    }

    override suspend fun apkTool(action: String, packages: String): ToolOutcome =
        apkToolWithEngine(action, packages, "auto")

    override suspend fun apkToolWithEngine(action: String, packages: String, engine: String): ToolOutcome {
        val preference = RuntimeToolRouting.parseEngine(engine)
        val verb = action.trim().lowercase()
        if (runtime == null) {
            return withEngineFooter(apkToolInProot(action, packages), RuntimeEngine.PROOT_RS)
        }
        return when (val route = RuntimeToolRouting.apkRoute(verb, preference, qemuReady())) {
            is ApkRouteDecision.Rejected -> ToolOutcome(route.message, true)
            is ApkRouteDecision.Proot -> withEngineFooter(apkToolInProot(action, packages), RuntimeEngine.PROOT_RS)
            is ApkRouteDecision.Vm -> withEngineFooter(apkToolInVm(action, packages), RuntimeEngine.QEMU_VM)
        }
    }

    /** 原有 proot-rs 极速模式下的 apk 工具完整实现 */
    private suspend fun apkToolInProot(action: String, packages: String): ToolOutcome {
        val verb = action.trim().lowercase()
        val raw = packages.trim()
        val tokens = if (raw.isEmpty()) emptyList() else raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val validName = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        val reporter = currentCoroutineContext()[ToolProgressReporter]
        if (verb == "repair") return repairApkPackages(validName)
        if (verb == "check") return runApkEnvProbe(tokens, validName)
        if (verb == "service") return runApkService(raw, reporter)
        val command: String
        val timeout: Long
        when (verb) {
            "search" -> {
                if (tokens.isEmpty()) return ToolOutcome("请在 packages 里填写要搜索的关键词，例如 curl 或 postgresql", true)
                val bad = tokens.firstOrNull { !validName.matches(it) }
                if (bad != null) return ToolOutcome("搜索关键词不合法：" + bad, true)
                // 本地索引缓存检索极快；若缓存为空或查询失败，自动刷新一次索引后重查，避免误报“没有该包”
                val local = linux.run("apk --no-progress search -q " + tokens.joinToString(" ") + " 2>&1", 30_000L)
                if (local.exitCode == 0 && local.output.isNotBlank()) {
                    return ToolOutcome("匹配包名（用 install 安装准确包名，别猜版本后缀）：\n" + local.output.trim().take(outputLimit))
                }
                linux.runApk("apk --no-progress update 2>&1", 90_000L)
                command = "apk --no-progress search -q " + tokens.joinToString(" ") + " 2>&1"
                timeout = 60_000L
            }

            "info" -> {
                if (tokens.isEmpty()) return ToolOutcome("请在 packages 里填写要查看的包名", true)
                val bad = tokens.firstOrNull { !validName.matches(it) }
                if (bad != null) return ToolOutcome("包名不合法：" + bad, true)
                command = "apk info -a " + tokens.joinToString(" ")
                timeout = 60_000L
            }

            "list" -> {
                command = if (tokens.isEmpty()) {
                    "apk info -v"
                } else {
                    val bad = tokens.firstOrNull { !validName.matches(it) }
                    if (bad != null) return ToolOutcome("包名不合法：" + bad, true)
                    "apk info -e " + tokens.joinToString(" ")
                }
                timeout = 60_000L
            }

            "install" -> {
                if (tokens.isEmpty()) return ToolOutcome("请在 packages 里填写要安装的包名，例如 curl 或 git", true)
                val bad = tokens.firstOrNull { !validName.matches(it) }
                if (bad != null) return ToolOutcome("包名不合法：" + bad, true)
                // 一次本地会话批量探测真实包名/别名/相近建议，1 个错名绝不拖垮整批安装
                val probe = linux.run(ApkPackageNames.buildResolutionScript(tokens), 60_000L)
                val resolution = ApkPackageNames.parseResolution(
                    com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(probe.output), tokens,
                )
                val mapText = if (resolution.mappings.isNotEmpty()) {
                    "已按 Alpine 实际软件源自动纠正包名：" + resolution.mappings.joinToString("、") { (a, b) -> "$a→$b" } + "。\n"
                } else ""
                val dropText = if (resolution.dropped.isNotEmpty()) {
                    "\n【以下请求包名在当前软件源不存在，已跳过以免整批回滚】\n" + resolution.dropped.joinToString("\n") { d ->
                        "- ${d.requested}" + (if (d.suggestions.isNotEmpty()) "（相近真实包名：${d.suggestions.joinToString("、")}）" else "（无相近建议，建议 search 换关键词）")
                    }
                } else ""
                if (resolution.toInstall.isEmpty()) {
                    if (resolution.dropped.isEmpty()) {
                        return ToolOutcome(
                            mapText + "目标包全部已安装（或已随其他包提供），跳过下载与求解（秒回）：" + tokens.joinToString("、") +
                                "\n提示：用 apk_tool(action='check', packages='" + tokens.joinToString(" ") + "') 一次确认命令路径、进程与 socket；启动 MariaDB 用 action='service'。",
                        )
                    }
                    return ToolOutcome(
                        mapText + "本次请求的包名经本地索引核对均不存在，未执行下载安装。" + dropText + recallApkExperiences(tokens),
                        true,
                    )
                }
                val skippedNote = buildString {
                    if (mapText.isNotEmpty()) append(mapText)
                    if (resolution.alreadyInstalled.isNotEmpty()) {
                        append("已自动跳过已装包：").append(resolution.alreadyInstalled.joinToString("、")).append("；\n")
                    }
                }
                return runApkInstallAndCollect(
                    missing = resolution.toInstall,
                    skippedNote = skippedNote,
                    reporter = reporter,
                    originalTokens = tokens,
                    mappingPairs = resolution.mappings,
                    droppedNote = dropText,
                )
            }

            "update" -> {
                command = "apk --no-progress update 2>&1"
                timeout = 120_000L
            }

            else -> return ToolOutcome("不支持的 action：" + action + "，可用 check / search / info / list / install / update / repair / service", true)
        }
        val result = if (verb == "update") {
            val parser = ApkProgressParser()
            val initial = if (verb == "install") "正在解析软件包索引…" else "正在更新软件源索引…"
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = null, text = initial))
            val outcome = linux.runApk(command, timeout) { chunk ->
                parser.feed(chunk)?.let { update -> reporter?.onProgress?.invoke(update) }
            }
            parser.finish(outcome.exitCode == 0).let { update ->
                reporter?.onProgress?.invoke(update)
            }
            outcome
        } else {
            linux.run(command, timeout)
        }
        val body = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(result.output).ifEmpty { "（没有输出）" }
        val prefix = ""
        val diagnosis = if (result.exitCode != 0 && verb == "update") {
            "\n【提示】软件源更新失败：检查当前网络/VPN 与 /etc/apk/repositories 镜像连通性，不要盲目换非 Alpine 系软件源。"
        } else {
            ""
        }
        return ToolOutcome(
            output = prefix + "退出码 " + result.exitCode + "\n" + clipToolBody(
                body = body,
                limit = outputLimit,
                captureTruncated = result.truncated,
                preferTail = result.exitCode != 0,
                hint = "可先用 apk_tool(action='search') 核对包名，或查看完整日志定位失败原因",
            ) + diagnosis,
            isError = result.exitCode != 0,
        )
    }

    // —— 虚拟机（QEMU Guest Agent + 持久 system.ext4 + OpenRC）apk 实现 ——

    private suspend fun vmApkExec(
        command: String,
        timeoutMs: Long,
        onChunk: (suspend (String) -> Unit)? = null,
    ): Result<VmCommandResult> = execInVm(command, timeoutMs, 512_000, onChunk)

    private fun vmFailureText(result: Result<VmCommandResult>): String? {
        result.exceptionOrNull()?.let { return it.message ?: it.javaClass.simpleName }
        val value = result.getOrNull() ?: return "没有返回执行结果"
        return value.failure
    }

    private fun vmApkOutcome(
        result: Result<VmCommandResult>,
        label: String,
        successPrefix: String = "",
    ): ToolOutcome {
        vmFailureText(result)?.let { failure ->
            return ToolOutcome("虚拟机内 $label 失败：$failure\n提示：请在「Linux 环境」页确认虚拟机状态与系统镜像。", true)
        }
        val value = result.getOrThrow()
        val clean = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(value.output).ifEmpty { "（没有输出）" }
        return ToolOutcome(
            output = successPrefix + "退出码 " + value.exitCode + "\n" + clipToolBody(
                body = clean,
                limit = outputLimit,
                captureTruncated = value.truncated,
                preferTail = value.exitCode != 0,
                hint = "可在虚拟机内查看 /var/log 或重新执行 apk_tool(action='check') 诊断",
            ),
            isError = value.exitCode != 0,
        )
    }

    private suspend fun runVmApkEnvProbe(
        tokens: List<String>,
        validName: Regex,
        reporter: ToolProgressReporter?,
    ): ToolOutcome {
        val bad = tokens.firstOrNull { !validName.matches(it) }
        if (bad != null) return ToolOutcome("check 的过滤词不合法：" + bad + "，请用包名或命令名（空格分隔）", true)
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 15, text = "正在虚拟机内读取包库、命令路径与进程状态…"))
        val startedAt = System.currentTimeMillis()
        val result = vmApkExec(com.wizard.wmb.core.agent.ApkEnvProbe.buildScript(tokens), 30_000L)
        vmFailureText(result)?.let { failure ->
            return ToolOutcome("虚拟机环境快检失败：$failure", true)
        }
        val value = result.getOrThrow()
        val elapsed = System.currentTimeMillis() - startedAt
        val clean = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(value.output)
        val probeFinished = clean.contains("## PROCS") && clean.contains("SOCK_MYSQL")
        if (value.exitCode != 0 && !probeFinished) {
            val reason = if (value.exitCode == -1) "已超时终止" else "异常退出"
            return ToolOutcome(
                "虚拟机环境快检未完成（退出码 " + value.exitCode + "，" + reason + "，耗时 " + elapsed + "ms），以下仅为部分输出不可当作完整结论：\n" + clean.takeLast(1_200),
                true,
            )
        }
        return ToolOutcome(
            "执行环境：QEMU 虚拟机（qemu-vm，持久 system.ext4 + OpenRC）\n" +
                com.wizard.wmb.core.agent.ApkEnvProbe.formatSummary(clean, hostProcesses = emptyList(), elapsedMs = elapsed),
        )
    }

    private suspend fun runVmSimpleApk(
        command: String,
        label: String,
        reporter: ToolProgressReporter?,
        timeoutMs: Long,
    ): ToolOutcome {
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = null, text = "正在虚拟机内执行 $label…"))
        return vmApkOutcome(vmApkExec(command, timeoutMs), label)
    }

    private suspend fun runVmStreamingApk(
        command: String,
        initialText: String,
        reporter: ToolProgressReporter?,
        timeoutMs: Long,
    ): ToolOutcome {
        val parser = ApkProgressParser()
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = null, text = initialText))
        val result = vmApkExec(command, timeoutMs) { chunk ->
            parser.feed(chunk)?.let { update -> reporter?.onProgress?.invoke(update) }
        }
        vmFailureText(result)?.let { failure ->
            return ToolOutcome("虚拟机软件源更新失败：$failure", true)
        }
        val value = result.getOrThrow()
        parser.finish(value.exitCode == 0).let { update -> reporter?.onProgress?.invoke(update) }
        return vmApkOutcome(result, "更新软件源索引")
    }

    private suspend fun runVmApkInstall(
        tokens: List<String>,
        validName: Regex,
        reporter: ToolProgressReporter?,
    ): ToolOutcome {
        if (tokens.isEmpty()) return ToolOutcome("请在 packages 里填写要安装的包名，例如 curl 或 git", true)
        val bad = tokens.firstOrNull { !validName.matches(it) }
        if (bad != null) return ToolOutcome("包名不合法：" + bad, true)
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 15, text = "正在虚拟机内核对包名与已装状态…"))
        val probe = vmApkExec(ApkPackageNames.buildResolutionScript(tokens), 120_000L)
        vmFailureText(probe)?.let { failure ->
            return ToolOutcome("虚拟机内解析包名失败：$failure", true)
        }
        val probeValue = probe.getOrThrow()
        val resolution = ApkPackageNames.parseResolution(
            com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(probeValue.output),
            tokens,
        )
        val mapText = if (resolution.mappings.isNotEmpty()) {
            "已按 Alpine 实际软件源自动纠正包名：" + resolution.mappings.joinToString("、") { (a, b) -> "$a→$b" } + "。\n"
        } else ""
        val dropText = if (resolution.dropped.isNotEmpty()) {
            "\n【以下请求包名在当前软件源不存在，已跳过以免整批回滚】\n" + resolution.dropped.joinToString("\n") { d ->
                "- ${d.requested}" + if (d.suggestions.isNotEmpty()) "（相近真实包名：${d.suggestions.joinToString("、")}）" else "（无相近建议，建议 search 换关键词）"
            }
        } else ""
        if (resolution.toInstall.isEmpty()) {
            return if (resolution.dropped.isEmpty()) {
                ToolOutcome(
                    mapText + "目标包全部已安装（或已随其他包提供），跳过下载与求解：" + tokens.joinToString("、") +
                        "\n提示：用 apk_tool(action='check', packages='" + tokens.joinToString(" ") + "') 确认命令路径与运行状态。",
                )
            } else {
                ToolOutcome(mapText + "本次请求的包名经本地索引核对均不存在，未执行下载安装。" + dropText, true)
            }
        }
        val skippedNote = buildString {
            if (mapText.isNotEmpty()) append(mapText)
            if (resolution.alreadyInstalled.isNotEmpty()) {
                append("已自动跳过已装包：").append(resolution.alreadyInstalled.joinToString("、")).append("；\n")
            }
        }
        val command = "apk --no-progress --wait 30 add " + resolution.toInstall.joinToString(" ") + " 2>&1"
        val parser = ApkProgressParser()
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = null, text = "正在虚拟机内下载并安装缺失包：" + resolution.toInstall.joinToString("、")))
        val result = vmApkExec(command, 300_000L) { chunk ->
            parser.feed(chunk)?.let { update -> reporter?.onProgress?.invoke(update) }
        }
        vmFailureText(result)?.let { failure ->
            return ToolOutcome("虚拟机内安装失败：$failure\n" + skippedNote + dropText, true)
        }
        val value = result.getOrThrow()
        parser.finish(value.exitCode == 0).let { update -> reporter?.onProgress?.invoke(update) }
        val cleanBody = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(value.output).ifEmpty { "（没有输出）" }
        val prefix = if (value.exitCode == 0) {
            skippedNote + "安装完成（退出码 0，本次仅安装缺失包：" + resolution.toInstall.joinToString("、") + "）。" +
                "软件包已写入持久系统盘，重启虚拟机后保留。\n"
        } else {
            skippedNote + "退出码 " + value.exitCode + "\n"
        }
        cachedContainerTools = null
        cachedContainerToolsAt = 0L
        return ToolOutcome(
            output = prefix + clipToolBody(
                body = cleanBody,
                limit = outputLimit,
                captureTruncated = value.truncated,
                preferTail = value.exitCode != 0,
                hint = "可先用 apk_tool(action='check') 检查命令与进程状态，或查看完整安装日志",
            ) + dropText,
            isError = value.exitCode != 0,
        )
    }

    /** 虚拟机内由 OpenRC 托管服务：装包 -> rc-service start -> 就绪检查 -> 加入 default 运行级 */
    private suspend fun runApkServiceInVm(rawPackages: String, reporter: ToolProgressReporter? = null): ToolOutcome {
        val tokens = rawPackages.trim().lowercase().split(Regex("[\\s,，、]+")).filter { it.isNotEmpty() }
        val validName = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        val canonical = ContainerServiceSpec.canonicalService(rawPackages)
        val serviceName = canonical ?: tokens.firstOrNull { validName.matches(it) }
            ?: return ToolOutcome("请在 packages 里填写要启动的服务名或包名（如 mariadb）。", true)
        if (!validName.matches(serviceName)) return ToolOutcome("服务名不合法：$serviceName", true)

        if (canonical == "mariadb") {
            val installed = vmApkExec("apk info -e mariadb >/dev/null 2>&1 && apk info -e mariadb-client >/dev/null 2>&1 && echo __OK__ || echo __NEED__", 20_000L)
            val need = installed.getOrNull()?.output?.contains("__NEED__") == true
            if (vmFailureText(installed) != null || need) {
                reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 20, text = "正在虚拟机内安装 MariaDB 组件…"))
                val install = runVmApkInstall(listOf("mariadb", "mariadb-client"), validName, reporter)
                if (install.isError) {
                    return ToolOutcome("MariaDB 所需组件在虚拟机内安装失败，未继续启动：\n" + install.output.take(2_200), true)
                }
            }
        }

        val initCheck = vmApkExec("test -x /etc/init.d/$serviceName && echo __OK__ || echo __MISSING__", 15_000L)
        vmFailureText(initCheck)?.let { return ToolOutcome("虚拟机服务检查失败：$it", true) }
        if (!initCheck.getOrThrow().output.contains("__OK__")) {
            val list = vmApkExec("ls /etc/init.d 2>/dev/null | tr '\\n' ' '", 10_000L).getOrNull()?.output?.trim().orEmpty()
            return ToolOutcome(
                "虚拟机内没有找到 OpenRC 服务「$serviceName」（/etc/init.d/$serviceName 不存在）。\n" +
                    "当前可用服务脚本：" + list.ifBlank { "（无）" } +
                    "\n请先用 apk_tool(action='install', packages='<包名>') 安装对应服务，或确认服务名。",
                true,
            )
        }

        if (canonical == "mariadb") {
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 45, text = "正在准备 MariaDB 数据目录…"))
            val initScript = "mkdir -p /run/mysqld /var/lib/mysql; " +
                "chown -R mysql:mysql /run/mysqld /var/lib/mysql 2>/dev/null || true; " +
                "chmod 755 /run/mysqld 2>/dev/null || true; " +
                "if [ ! -d /var/lib/mysql/mysql ]; then " +
                "(mariadb-install-db --user=mysql --datadir=/var/lib/mysql --skip-test-db 2>&1 || " +
                "mysql_install_db --user=mysql --datadir=/var/lib/mysql --skip-test-db 2>&1) > /tmp/wmb-mariadb-init.log 2>&1; " +
                "fi; echo __INIT_DONE__"
            val init = vmApkExec(initScript, 120_000L)
            vmFailureText(init)?.let { return ToolOutcome("MariaDB 数据目录初始化失败：$it", true) }
            if (!init.getOrThrow().output.contains("__INIT_DONE__")) {
                val log = vmApkExec("tail -n 25 /tmp/wmb-mariadb-init.log 2>/dev/null || true", 15_000L)
                    .getOrNull()?.output?.trim().orEmpty()
                return ToolOutcome("MariaDB 数据目录初始化失败：\n" + log.ifBlank { init.getOrThrow().output.take(1_200) }, true)
            }
        }

        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 55, text = "正在虚拟机内通过 OpenRC 启动 $serviceName…"))
        val started = vmApkExec("rc-service $serviceName start 2>&1", 60_000L)
        vmFailureText(started)?.let { return ToolOutcome("虚拟机内启动 $serviceName 失败：$it", true) }
        val startValue = started.getOrThrow()
        if (startValue.exitCode != 0) {
            return ToolOutcome(
                "虚拟机内 OpenRC 启动 $serviceName 失败（退出码 ${startValue.exitCode}）：\n" + startValue.output.takeLast(1_800),
                true,
            )
        }

        if (canonical == "mariadb") {
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 72, text = "正在等待 MariaDB 通过 ping 健康检查…"))
            val waitScript = "for i in \$(seq 1 30); do " +
                "if mariadb-admin -uroot --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1 || " +
                "mysqladmin -uroot --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then echo READY; exit 0; fi; " +
                "sleep 1; done; echo NOT_READY; exit 1"
            val wait = vmApkExec(waitScript, 45_000L)
            vmFailureText(wait)?.let { return ToolOutcome("等待 MariaDB 就绪失败：$it", true) }
            val waitValue = wait.getOrThrow()
            if (waitValue.exitCode != 0 || !waitValue.output.contains("READY")) {
                val log = vmApkExec("tail -n 25 /var/log/mariadb/mariadb.log 2>/dev/null || tail -n 25 /var/log/mysql.err 2>/dev/null || true", 15_000L)
                    .getOrNull()?.output?.trim().orEmpty()
                return ToolOutcome(
                    "MariaDB 已发起 OpenRC 启动但 30 秒内未通过 ping 健康检查。\n启动输出：\n" + startValue.output.take(1_200) +
                        "\n日志尾部：\n" + log.ifBlank { "（无可用日志）" }.take(1_500),
                    true,
                )
            }
        }
        val status = vmApkExec("rc-service $serviceName status 2>&1", 20_000L).getOrNull()
        vmApkExec("rc-update add $serviceName default 2>&1 || true", 20_000L)
        val version = if (canonical == "mariadb") {
            vmApkExec("mariadb --version 2>&1 || mariadbd --version 2>&1", 15_000L).getOrNull()?.output?.trim().orEmpty()
        } else {
            ""
        }
        return ToolOutcome(
            buildString {
                append("服务已由虚拟机 OpenRC 启动并验证：").append(serviceName).append("\n")
                if (version.isNotBlank()) append("版本：").append(version.lineSequence().first().take(200)).append("\n")
                append("运行级：已加入 default（重启虚拟机后自动启动）\n")
                append("状态：").append(status?.output?.trim()?.lineSequence()?.firstOrNull()?.take(200) ?: "started").append("\n")
                append("说明：虚拟机模式拥有完整 OpenRC 与持久系统盘，数据目录位于 /var/lib/ 下并由数据盘持久保存；")
                append("请直接在虚拟机内连接 localhost 对应端口（例如 MariaDB 127.0.0.1:3306 / /run/mysqld/mysqld.sock）。\n")
                append("启动输出：\n").append(startValue.output.trim().takeLast(800))
            },
        )
    }

    /** 虚拟机内 apk 工具入口：与 proot 实现保持相同的动作集合与输出结构 */
    private suspend fun apkToolInVm(action: String, packages: String): ToolOutcome {
        val verb = action.trim().lowercase()
        val raw = packages.trim()
        val tokens = if (raw.isEmpty()) emptyList() else raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val validName = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        val reporter = currentCoroutineContext()[ToolProgressReporter]
        return when (verb) {
            "repair" -> runVmSimpleApk("apk --no-progress fix 2>&1", "修复软件包", reporter, 180_000L)
            "check" -> runVmApkEnvProbe(tokens, validName, reporter)
            "service" -> runApkServiceInVm(raw, reporter)
            "search" -> {
                if (tokens.isEmpty()) return ToolOutcome("请在 packages 里填写要搜索的关键词，例如 curl 或 postgresql", true)
                val bad = tokens.firstOrNull { !validName.matches(it) }
                if (bad != null) return ToolOutcome("搜索关键词不合法：" + bad, true)
                val local = vmApkExec("apk --no-progress search -q " + tokens.joinToString(" ") + " 2>&1", 30_000L)
                vmFailureText(local)?.let { return ToolOutcome("虚拟机内搜索包失败：$it", true) }
                val localValue = local.getOrThrow()
                if (localValue.exitCode == 0 && localValue.output.isNotBlank()) {
                    return ToolOutcome(
                        "匹配包名（用 install 安装准确包名，别猜版本后缀）：\n" + localValue.output.trim().take(outputLimit) +
                            "\n（查询来自 qemu-vm 持久系统盘）",
                    )
                }
                vmApkExec("apk --no-progress update 2>&1", 90_000L)
                vmApkOutcome(vmApkExec("apk --no-progress search -q " + tokens.joinToString(" ") + " 2>&1", 60_000L), "搜索包")
            }
            "info" -> {
                if (tokens.isEmpty()) return ToolOutcome("请在 packages 里填写要查看的包名", true)
                val bad = tokens.firstOrNull { !validName.matches(it) }
                if (bad != null) return ToolOutcome("包名不合法：" + bad, true)
                vmApkOutcome(vmApkExec("apk info -a " + tokens.joinToString(" "), 60_000L), "查看包详情")
            }
            "list" -> {
                val command = if (tokens.isEmpty()) {
                    "apk info -v"
                } else {
                    val bad = tokens.firstOrNull { !validName.matches(it) }
                    if (bad != null) return ToolOutcome("包名不合法：" + bad, true)
                    "apk info -e " + tokens.joinToString(" ")
                }
                vmApkOutcome(vmApkExec(command, 60_000L), "查询已装包")
            }
            "install" -> runVmApkInstall(tokens, validName, reporter)
            "update" -> runVmStreamingApk("apk --no-progress update 2>&1", "正在更新虚拟机软件源索引…", reporter, 120_000L)
            else -> ToolOutcome("不支持的 action：" + action + "，可用 check / search / info / list / install / update / repair / service", true)
        }
    }

    /** action=check：一次容器会话完成 OS/镜像/磁盘、命令路径与版本、包状态、进程与 socket 快检 */
    private suspend fun runApkEnvProbe(tokens: List<String>, validName: Regex): ToolOutcome {
        val bad = tokens.firstOrNull { !validName.matches(it) }
        if (bad != null) return ToolOutcome("check 的过滤词不合法：" + bad + "，请用包名或命令名（空格分隔）", true)
        val reporter = currentCoroutineContext()[ToolProgressReporter]
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 15, text = "正在读取容器本地包库与命令路径（免跑二进制版本命令）…"))
        val startedAt = System.currentTimeMillis()
        val result = linux.run(com.wizard.wmb.core.agent.ApkEnvProbe.buildScript(tokens), 30_000L)
        val elapsed = System.currentTimeMillis() - startedAt
        val clean = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(result.output)
        // 标记行都跑到最后了说明脚本实际执行完毕，退出码异常（如会话收尾丢失）不再按失败截断
        val probeFinished = clean.contains("## PROCS") && clean.contains("SOCK_MYSQL")
        if (result.exitCode != 0 && !probeFinished) {
            val reason = if (result.exitCode == -1) "已超时终止" else "异常退出"
            return ToolOutcome(
                "环境快检未完成（退出码 " + result.exitCode + "，" + reason + "，耗时 " + elapsed + "ms），以下仅为部分输出不可当作完整结论：\n" + clean.takeLast(1_200),
                true,
            )
        }
        val hostProcs = com.wizard.wmb.core.agent.ApkEnvProbe.probeHostServiceProcesses()
        return ToolOutcome(
            com.wizard.wmb.core.agent.ApkEnvProbe.formatSummary(clean, hostProcesses = hostProcs, elapsedMs = elapsed),
            isError = false,
        )
    }

    /** 只安装缺失包：复用本地 APKINDEX 缓存、纯文本输出，失败时自动附本地索引快速 simulate 诊断 */
    private suspend fun runApkInstallAndCollect(
        missing: List<String>,
        skippedNote: String,
        reporter: ToolProgressReporter?,
        originalTokens: List<String> = missing,
        mappingPairs: List<Pair<String, String>> = emptyList(),
        droppedNote: String = "",
    ): ToolOutcome {
        val command = "apk --no-progress --wait 30 add " + missing.joinToString(" ") + " 2>&1"
        val parser = ApkProgressParser()
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = null, text = "正在解析缺失软件包…"))
        var result = linux.runApk(command, 240_000L) { chunk ->
            parser.feed(chunk)?.let { update -> reporter?.onProgress?.invoke(update) }
        }
        parser.finish(result.exitCode == 0).let { reporter?.onProgress?.invoke(it) }
        var selfHealNote = ""
        var worldRemoved = emptySet<String>()
        var body = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(result.output)
        val solverFailure = result.exitCode != 0 &&
            (body.contains("unable to select packages") || body.contains("no such package") || body.contains("world["))
        if (solverFailure) {
            // world 残留自动自愈：无需模型再调一轮 repair，原地备份清理后重试一次
            val (removed, cleanError) = cleanInvalidWorldPackages(Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$"))
            worldRemoved = removed
            if (cleanError.isNotEmpty()) {
                selfHealNote = "【world 自动清理未完成】" + cleanError + "\n"
            } else if (removed.isNotEmpty()) {
                val retryParser = ApkProgressParser()
                reporter?.onProgress?.invoke(ToolProgressUpdate(percent = null, text = "已清理 world 残留，正在重试安装…"))
                result = linux.runApk(command, 240_000L) { chunk ->
                    retryParser.feed(chunk)?.let { update -> reporter?.onProgress?.invoke(update) }
                }
                retryParser.finish(result.exitCode == 0).let { reporter?.onProgress?.invoke(it) }
                selfHealNote = "【自动自愈】已自动清除 /etc/apk/world 中 " + removed.size + " 个不存在包名残留（" +
                    removed.joinToString("、") + "），原文件备份在 /etc/apk/world.wizard-bak，并已原地重试安装：\n"
                body = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(result.output)
            }
        }
        if (result.exitCode == 0) {
            cachedContainerTools = null
            cachedContainerToolsAt = 0L
        }
        val cleanBody = body.ifEmpty { "（没有输出）" }
        val experienceNote = if (result.exitCode == 0) {
            saveApkHealingExperience(originalTokens, missing, mappingPairs, worldRemoved)
        } else ""
        val diagnosis = if (result.exitCode != 0) {
            buildApkInstallFailureDiagnosis(missing, cleanBody) + recallApkExperiences(originalTokens)
        } else {
            ""
        }
        val prefix = when {
            result.exitCode == 0 -> selfHealNote + skippedNote + "安装完成（退出码 0，本次仅安装缺失包：" + missing.joinToString("、") + "）。" +
                "建议下一步用 apk_tool(action='check', packages='" + missing.joinToString(" ") + "') 一次确认命令与运行状态；若要启动 MariaDB 直接调 apk_tool(action='service', packages='mariadb')。\n"
            else -> selfHealNote + skippedNote + "退出码 " + result.exitCode + "\n"
        }
        cachedContainerTools = null
        cachedContainerToolsAt = 0L
        return ToolOutcome(
            output = prefix + clipToolBody(
                body = cleanBody,
                limit = outputLimit,
                captureTruncated = result.truncated,
                preferTail = result.exitCode != 0,
                hint = "可先用 apk_tool(action='search') 核对包名，或按下方诊断建议处理",
            ) + droppedNote + diagnosis + experienceNote,
            isError = result.exitCode != 0,
        )
    }

    /** 容器内无 openrc 服务托管：预检初始化数据目录 -> 后台 job 直起守护进程 -> 轮询健康检查直到就绪 */
    private suspend fun runApkService(rawPackages: String, reporter: ToolProgressReporter? = null): ToolOutcome {
        val service = ContainerServiceSpec.canonicalService(rawPackages)
            ?: return ToolOutcome(
                "暂不支持托管服务「" + rawPackages + "」。当前支持 mariadb（兼容 mysql 别名）。" +
                    "本容器无 openrc/init，其他服务请勿用 rc-service，改用 job(action='start', command='<前台守护命令>') 启动后用 apk_tool(action='check') 验证进程。",
                true,
            )
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 10, text = "正在检查 MariaDB 安装与运行状态…"))
        suspend fun runPrecheck(): Pair<Int, String> {
            val r = linux.run(ContainerServiceSpec.buildMariaPrecheckScript(), 60_000L)
            return r.exitCode to com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(r.output)
        }

        var (preCode, cleanPre) = runPrecheck()
        if (cleanPre.contains("NEED_PKG:")) {
            val needLine = cleanPre.lineSequence().firstOrNull { it.contains("NEED_PKG:") }.orEmpty()
            val pkgs = needLine.substringAfter("NEED_PKG:").trim()
                .split(Regex("\\s+"))
                .map { it.trim() }
                .filter { Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$").matches(it) }
                .distinct()
            val toInstall = pkgs.ifEmpty { listOf("mariadb", "mariadb-client") }
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 20, text = "正在自动安装缺失组件：" + toInstall.joinToString("、")))
            val installed = runApkInstallAndCollect(
                missing = toInstall,
                skippedNote = "service 自动补齐缺失依赖：",
                reporter = reporter,
                originalTokens = toInstall,
            )
            if (installed.isError) {
                return ToolOutcome("MariaDB 所需组件自动安装失败，未继续启动：\n" + installed.output.take(2_200), true)
            }
            preCode = -99
            val again = runPrecheck()
            preCode = again.first
            cleanPre = again.second
            if (cleanPre.contains("NEED_PKG:")) {
                return ToolOutcome("自动安装后仍缺少服务组件（预检退出码 " + preCode + "）：\n" + cleanPre.takeLast(1_200), true)
            }
        }

        if (cleanPre.contains("ALREADY_RUNNING")) {
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 85, text = "MariaDB 已在运行，验证版本与连接…"))
            val ver = linux.run(ContainerServiceSpec.mariaVersionScript(), 20_000L).output.trim()
            if (ver.isNotBlank()) {
                linux.run(ContainerServiceSpec.markAuthReadyScript(), 15_000L)
                return ToolOutcome(ContainerServiceSpec.parseReadyServiceMessage("", ver, alreadyRunning = true), false)
            }
            // 旧实例 root 默认 unix_socket 认证在 proot 下报 1698：仅当尚未做过认证标记时安全重启一次做 init-file 初始化
            val authDone = linux.run("test -f /var/lib/mysql/.wizard-auth-ready && echo YES || echo NO", 15_000L).output.trim()
            if (!authDone.endsWith("YES")) {
                reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 40, text = "正在重启旧实例并修正 root socket 认证（一次性）…"))
                linux.run(ContainerServiceSpec.stopMariaDaemonScript(), 20_000L)
                linux.run("rm -f /var/lib/mysql/.wizard-init-auth.sql", 10_000L)
                val (reCode, rePre) = runPrecheck()
                if (!precheckCompleted(rePre)) {
                    val codeNote = if (reCode == -1) "退出码 -1，60 秒超时被终止" else "退出码 " + reCode
                    return ToolOutcome("MariaDB 认证修复重启前预检未通过（" + codeNote + "）：\n" + rePre.takeLast(1_200), true)
                }
            } else {
                return ToolOutcome(
                    "MariaDB 进程在运行，但当前 root 密码非空或查询失败（未重置以免覆盖你自改密码）。请使用正确账号密码连接，或确认密码后再试。",
                    true,
                )
            }
        }

        if (!precheckCompleted(cleanPre)) {
            val codeNote = if (preCode == -1) "退出码 -1，60 秒超时被终止" else "退出码 " + preCode
            return ToolOutcome(
                "MariaDB 启动前初始化未通过（" + codeNote + "）：\n" + cleanPre.takeLast(1_800) +
                    "\n建议：先用 apk_tool(action='install', packages='mariadb mariadb-client') 确认包装齐，或把报错日志贴出来定位。",
                true,
            )
        }

        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 55, text = "正在后台拉起 mariadbd 守护进程…"))
        var jobStart = startBackgroundJob(ContainerServiceSpec.mariaDaemonCommand(), fakeRoot = false)
        if (jobStart.isError) {
            // 首次启动立即失败时，自动清理一次强杀/崩溃遗留的 pid 与 socket 后重试，不再让模型手动 pkill 或清文件
            reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 62, text = "MariaDB 启动失败，清理遗留 pid/socket 后重试…"))
            linux.run(ContainerServiceSpec.cleanStaleMariaFilesScript(), 15_000L)
            jobStart = startBackgroundJob(ContainerServiceSpec.mariaDaemonCommand(), fakeRoot = false)
            if (jobStart.isError) {
                return ToolOutcome("MariaDB 后台守护启动失败：\n" + jobStart.output, true)
            }
        }
        reporter?.onProgress?.invoke(ToolProgressUpdate(percent = 70, text = "正在容器内等待服务就绪与 ping 验证（最长 30 秒）…"))
        val waitRes = linux.run(ContainerServiceSpec.mariaWaitReadyScript(30), 45_000L)
        if (waitRes.exitCode == 0 && ContainerServiceSpec.isReadyOutput(waitRes.output)) {
            linux.run(ContainerServiceSpec.markAuthReadyScript(), 15_000L)
            val ver = linux.run(ContainerServiceSpec.mariaVersionScript(), 20_000L).output.trim()
            val expNote = withTimeoutOrNull(5_000L) { saveServiceExperience() }.orEmpty()
            return ToolOutcome(ContainerServiceSpec.parseReadyServiceMessage(jobStart.output, ver, alreadyRunning = false) + expNote, false)
        }
        val jobId = Regex("job-\\d+").find(jobStart.output)?.value
        val logTail = if (jobId != null) {
            linux.run("tail -n 25 " + JOB_DIR + "/" + jobId + ".log 2>/dev/null || true", 15_000L).output.trim()
        } else ""
        val expHint = withTimeoutOrNull(2_500L) { recallApkExperiences(listOf("mariadb")) }.orEmpty()
        return ToolOutcome(
            "MariaDB 已发起后台启动但 30 秒内未通过 ping 健康检查。\n任务信息：" + jobStart.output.take(400) +
                "\n真实启动日志尾部：\n" + logTail.take(1_800) +
                "\n提示：先看日志具体报错（如数据目录被其他实例锁定/参数冲突），不要盲目重复启动多个实例。" + expHint,
            true,
        )
    }

    /**
     * 预检脚本是否真正跑到最后一步：结尾的 INIT_OK 是最后一条输出，
     * 只要出现就说明前面的建目录、授权与初始化都已成功，即便退出码因会话收尾丢失（-1）也不再误报失败。
     */
    private fun precheckCompleted(cleanOutput: String): Boolean =
        cleanOutput.lineSequence().any { it.trim() == "INIT_OK" }

    /** 工具结果侧即时召回已沉淀的排障经验（PG 未就绪时不触发安装初始化，超时不阻塞主链路） */
    private suspend fun recallApkExperiences(tokens: List<String>): String {
        if (tokens.isEmpty()) return ""
        if (!linux.isReady() || !linux.isProvisioned()) return ""
        return try {
            withTimeoutOrNull(2_500L) {
                val q = (tokens.take(8).joinToString(" ") + " 排障经验 apk mariadb 包名 服务启动").take(240)
                val outcome = memoryTool("search", "", q, -1L, 6, ExperienceMemory.KIND, 0.0, "workspace")
                if (outcome.isError) "" else {
                    val items = ExperienceMemory.summarizeRecalled(outcome.output, maxItems = 2, maxCharsPerItem = 240)
                    if (items.isEmpty()) "" else "\n\n【历史已验证排障经验（来自记忆库，可直接复用）】\n" +
                        items.joinToString("\n") { "- $it" }
                }
            }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    /** 包名纠正或 world 残留清理并安装成功后：自动沉淀已验证经验到工作区记忆，通用坑位同步进入全局待审批队列 */
    private suspend fun saveApkHealingExperience(
        originalTokens: List<String>,
        resolvedTokens: List<String>,
        mappingPairs: List<Pair<String, String>>,
        worldRemoved: Set<String>,
    ): String {
        if (mappingPairs.isEmpty() && worldRemoved.isEmpty()) return ""
        if (!linux.isReady()) return ""
        return try {
            val mapDesc = mappingPairs.joinToString("、") { (a, b) -> "$a→$b" }
            val content = ExperienceMemory.buildContent(
                topic = "Alpine apk 包名与 world 残留排障",
                environment = "Alpine Linux 3.25 容器（apk-tools 3）",
                symptom = buildString {
                    if (originalTokens.isNotEmpty()) append("安装请求包含 ").append(originalTokens.joinToString("、")).append(" 时报 unable to select packages / no such package / 整批失败")
                    if (worldRemoved.isNotEmpty()) append("；/etc/apk/world 残留无效包名（").append(worldRemoved.joinToString("、")).append("）导致每次 apk add 连带报 N errors 退出码 2")
                }.ifBlank { "apk 安装报包不存在" },
                rootCause = buildString {
                    if (mapDesc.isNotEmpty()) append("请求包名不是当前软件源真实包名（Alpine 包名与 Debian 不同或 cli/json 已并入主包），部分无效名导致整批求解回滚")
                    if (worldRemoved.isNotEmpty() && length > 0) append("；")
                    if (worldRemoved.isNotEmpty()) append("world 文件残留软件源已不存在的包名，apk 每次都会重试它们")
                },
                solution = buildString {
                    if (mappingPairs.isNotEmpty()) append("直接使用真实包名安装：apk_tool(action='install', packages='").append(resolvedTokens.joinToString(" ")).append("')")
                    if (worldRemoved.isNotEmpty()) {
                        if (isNotEmpty()) append("；同时清理 world：")
                        append("调用 apk_tool(action='repair') 或在 install 触发自动清理（自动备份到 /etc/apk/world.wizard-bak 并只删 no such package 行）")
                    }
                    append("；装完用 apk_tool(action='check') 一次验证，不要因非零退出码盲目重装")
                },
            )
            val drafts = mutableListOf(ExperienceMemory.workspaceDraft(content, 0.88))
            val commonTokens = setOf("mariadb-server", "mysql-server", "mysql", "php83-cli", "php83-json", "php-cli", "php-json")
            if (mappingPairs.any { it.first in commonTokens }) {
                drafts.add(ExperienceMemory.globalPromotionDraft(content, 0.86))
            }
            val saved = withTimeoutOrNull(5_000L) { memoryStoreBatch(drafts) }
            if (saved == null || saved.isError) "" else "\n\n【经验已自动沉淀】本次已验证的包名纠正/清理方案已写入工作区长期记忆（下次 apk 安装会自动召回）" +
                (if (drafts.size > 1) "，并已提交 1 条全局经验待审批（memory_review(action='pending') 可查看）。" else "。")
        } catch (_: Throwable) {
            ""
        }
    }

    /** 首次在无 openrc 容器内把 MariaDB 从零拉起成功后，自动沉淀可复用服务启动经验 */
    private suspend fun saveServiceExperience(): String {
        if (!linux.isReady()) return ""
        return try {
            val content = ExperienceMemory.buildContent(
                topic = "Alpine 容器无 openrc 启动 MariaDB",
                environment = "精简 Alpine 3.25 容器（无运行中的 openrc/init）",
                symptom = "rc-service mariadb start 起不来；数据目录未初始化导致 mariadbd 报 InnoDB/Aria not initialized 退出；ping 通但 mariadb -uroot 报 ERROR 1698 Access denied for user root@localhost（root 默认 unix_socket 插件与 proot -0 伪造 uid 冲突）",
                rootCause = "容器不运行 openrc/init，服务脚本不会常驻守护；MariaDB 首次启动必须先 mariadb-install-db 初始化 /var/lib/mysql 并准备 /run/mysqld 权限；默认 root 用 unix_socket 认证在 proot 下 peer uid 不匹配，需用 mariadbd --init-file 临时改为 mysql_native_password 空密码",
                solution = "直接调用 apk_tool(action='service', packages='mariadb')：自动初始化数据目录、临时 --init-file 配置 root 空密码 native 认证、用后台 job 常驻执行 mariadbd 并轮询 mariadb-admin ping 验证就绪；连接用 mariadb -uroot 或 PDO 127.0.0.1:3306 用户 root 密码空字符串",
            )
            val drafts = listOf(
                ExperienceMemory.workspaceDraft(content, 0.9),
                ExperienceMemory.globalPromotionDraft(content, 0.88),
            )
            val saved = withTimeoutOrNull(5_000L) { memoryStoreBatch(drafts) }
            if (saved == null || saved.isError) "" else "\n【排障经验已沉淀】「无 init 容器启动 MariaDB」经验已写入工作区长期记忆并提交全局待审批，下次遇到同类环境可直接命中。"
        } catch (_: Throwable) {
            ""
        }
    }

    /** 检查并清除 /etc/apk/world 中软件源已不存在的包名残留（备份并保留版本约束行）。返回 Pair(移除包名集合, 错误说明) */
    private suspend fun cleanInvalidWorldPackages(validName: Regex): Pair<Set<String>, String> {
        val worldTokens = readApkWorldTokens()
        if (worldTokens.isEmpty()) return emptySet<String>() to ""
        val simKeys = worldTokens.map { worldPackageKey(it) }.filter { validName.matches(it) }.distinct()
        if (simKeys.isEmpty()) return emptySet<String>() to ""
        val sim = linux.runApk("apk --no-progress add --simulate " + simKeys.joinToString(" ") + " 2>&1", 90_000L)
        val simClean = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(sim.output)
        val missing = com.wizard.wmb.core.agent.ApkOutputSupport.missingPackageNames(simClean).filter { it in simKeys }.toSet()
        if (missing.isEmpty()) return emptySet<String>() to ""
        linux.run("cp /etc/apk/world /etc/apk/world.wizard-bak 2>/dev/null || true", 20_000L)
        val (remaining, _) = com.wizard.wmb.core.agent.ApkOutputSupport.cleanWorldLines(worldTokens, missing)
        val content = if (remaining.isEmpty()) "" else remaining.joinToString("\n", postfix = "\n")
        val cmds = ContainerFiles.writeCommands("/etc/apk/world", content)
        val writeResult = linux.run("set -e\n" + cmds.joinToString("\n"), 30_000L)
        return if (writeResult.exitCode != 0) {
            emptySet<String>() to "清理 /etc/apk/world 写入失败：" + writeResult.output.take(400)
        } else {
            missing to ""
        }
    }

    /** 返回 /etc/apk/world 原始有效行（保留版本约束如 curl>=8.0 或标签 @edge，重写时不误删合法行） */
    private suspend fun readApkWorldTokens(): List<String> {
        val r = linux.run("cat /etc/apk/world 2>/dev/null || true", 20_000L)
        if (r.exitCode != 0) return emptyList()
        return r.output.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()
    }

    private fun worldPackageKey(line: String): String = com.wizard.wmb.core.agent.ApkOutputSupport.worldLinePackageKey(line)

    /** 安装失败时补跑一次只读 simulate（不改系统状态），把包名解析失败原因和 world 残留直接附在同一轮结果里 */
    private suspend fun buildApkInstallFailureDiagnosis(tokens: List<String>, body: String): String = runCatching {
        val sim = linux.runApk(
            "apk --no-progress add --simulate " + tokens.joinToString(" ") + " 2>&1",
            90_000L,
        )
        val simClean = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(sim.output)
        val combined = body + "\n" + simClean
        val missing = com.wizard.wmb.core.agent.ApkOutputSupport.missingPackageNames(combined)
        val worldForced = com.wizard.wmb.core.agent.ApkOutputSupport.worldConstrainedPackages(combined)
        val worldKeys = readApkWorldTokens().map { worldPackageKey(it) }.toSet()
        val worldResidue = missing.filter { it in worldKeys }

        val errors = (com.wizard.wmb.core.agent.ApkOutputSupport.errorLines(simClean) +
            com.wizard.wmb.core.agent.ApkOutputSupport.errorLines(body)).distinct().take(14)
        val lockContention = listOf("Unable to lock database", "Failed to open apk database", "Resource temporarily unavailable", "database is locked")
            .any { combined.contains(it, ignoreCase = true) }
        buildString {
            append("\n\n【apk 自动诊断】")
            if (lockContention) {
                append("\n- 检测到并发包数据库锁冲突（Unable to lock database / Failed to open apk database）：说明当时有另一个 apk 进程正在运行或抢锁中断，后续提取报错与 N errors 多由抢锁引起，而不是包本身有问题。" +
                    "禁止原样重试 5 次或盲跑 apk fix；app 内 LinuxEnv 已对所有 apk 写操作加互斥锁与 flock，请只保留一次 apk_tool 调用串行执行，并用 ps 检查残留 apk 进程结束后再试。")
            }
            if (missing.isNotEmpty()) {
                append("\n- 无法解析的包名：").append(missing.joinToString("、"))
            }
            if (worldResidue.isNotEmpty() || worldForced.isNotEmpty()) {
                append("\n- 疑似 /etc/apk/world 残留拖累：")
                    .append((worldResidue + worldForced).distinct().joinToString("、"))
                    .append("。world 里存在软件源中已不存在的包名时，每次任何 apk add 都会连带失败（即使其它包已装上）。")
            }
            if (errors.isNotEmpty()) {
                append("\n- 具体报错：\n").append(errors.joinToString("\n"))
            } else if (simClean.isNotBlank()) {
                append("\n- 模拟安装输出尾部：\n").append(simClean.takeLast(1_200))
            }
            if (lockContention) {
                append("\n- 锁冲突处理：先串行等待当前正在跑的 apk 结束（ps 查看），后续统一走 apk_tool(install) 单入口；不要盲目并行多个 shell 同时执行 apk add。")
            } else if (worldResidue.isNotEmpty() || worldForced.isNotEmpty()) {
                append("\n- 处理建议：调用 apk_tool({action:\"repair\"}) 自动备份并清理 /etc/apk/world 里的无效残留包名后重试，无需手动逐行改文件。")
            } else {
                append("\n- 处理建议：先用 apk_tool(action:\"search\", packages:\"关键词\") 核对正确包名（Alpine 版本间包名常调整/合并）再重装。若报错是镜像 404、哈希校验或下载超时而非 no such package，先调 apk_tool(action:\"update\") 刷新本地索引缓存后重试。")
            }
            append("\n- 提醒：退出码非 0 不等于所有包都没装上！部分依赖收尾失败时大部分包已安装就位。请先调用 apk_tool(action:\"check\", packages:\"关键包名与命令名\") 一次验证命令、进程和 socket 是否已就绪，已可用就直接继续配置服务，不要反复整体重装。")
        }
    }.getOrElse { "\n（失败诊断执行异常：" + (it.message ?: "未知原因") + "）" }

    /**
     * repair：用 apk 模拟解析检查整个 /etc/apk/world，找出软件源已不存在的包名（no such package），
     * 先备份 /etc/apk/world.wizard-bak，再只移除这些无效行并执行 apk fix。
     */
    private suspend fun repairApkPackages(validName: Regex): ToolOutcome {
        val worldTokens = readApkWorldTokens()
        val (removed, cleanError) = cleanInvalidWorldPackages(validName)
        if (cleanError.isNotEmpty()) return ToolOutcome(cleanError + "（原文件备份在 /etc/apk/world.wizard-bak）", true)
        if (removed.isNotEmpty()) {
            val remaining = readApkWorldTokens()
            val fix = linux.runApk("apk --no-progress fix 2>&1", 180_000L)
            cachedContainerTools = null
            cachedContainerToolsAt = 0L
            val fixBody = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(fix.output)
            return ToolOutcome(
                output = buildString {
                    append("已清理 /etc/apk/world 中 ").append(removed.size).append(" 个不存在的包名残留：")
                        .append(removed.joinToString("、")).append('\n')
                    append("原文件已备份到 /etc/apk/world.wizard-bak，剩余有效 world 包 ").append(remaining.size).append(" 个。\n")
                    append("随后 apk fix 退出码 ").append(fix.exitCode).append("\n")
                    if (fixBody.isNotBlank()) append(ApkOutputSupportClip(fixBody))
                    if (fix.exitCode != 0) {
                        append("\n提示：world 无效项已移除；若 fix 仍报错，通常是本次软件源网络/镜像下载问题，可按上面的 ERROR 处理后重试，或重新执行原安装。")
                    }
                },
                isError = fix.exitCode != 0,
            )
        }
            // 未发现 no such package 残留，执行常规 apk fix 并如实返回结果
        val fix = linux.runApk("apk --no-progress fix 2>&1", 120_000L)
        val fixBody = com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(fix.output)
        return ToolOutcome(
            output = buildString {
                append("未发现 /etc/apk/world 里不存在的包名残留（no such package），world 共 ").append(worldTokens.size).append(" 项。\n")
                append("常规 apk fix 退出码 ").append(fix.exitCode)
                if (fixBody.isNotBlank()) append("\n").append(ApkOutputSupportClip(fixBody))
            },
            isError = fix.exitCode != 0,
        )
    }

    private fun ApkOutputSupportClip(text: String): String =
        com.wizard.wmb.core.agent.ApkOutputSupport.clipHeadTail(com.wizard.wmb.core.agent.ApkOutputSupport.stripControlCodes(text), 2_000, preferTail = true)

    override suspend fun memoryTool(
        action: String,
        content: String,
        query: String,
        id: Long,
        limit: Int,
        kind: String,
        minScore: Double,
        scope: String,
    ): ToolOutcome {
        val verb = action.trim().lowercase()
        if (!linux.isReady()) {
            return ToolOutcome("本地 Linux 环境还没装好，请先在「我的 → Linux 环境」里下载安装。", true)
        }
        if (!linux.ensureProvisioned()) {
            return ToolOutcome(
                "内置记忆库还没准备好：" + (linux.provisionError() ?: "请到「我的 → Linux 环境」查看状态并重试。"),
                true,
            )
        }
        val count = limit.coerceIn(1, 20)
        val workspaceId = currentWorkspaceId()
        val taskId = currentTaskId()
        val conversationId = if (taskId == "default") "" else taskId

        suspend fun exec(sqlText: String, timeoutMs: Long = 60_000L): Pair<Int, List<String>> {
            val result = memoryDb.query(sqlText, tupleOnly = true, timeoutMs = timeoutMs)
            if (result.exitCode != 0) return result.exitCode to listOf(result.output.trim())
            return 0 to result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }

        suspend fun fail(prefix: String, code: Int, lines: List<String>): ToolOutcome {
            val detail = lines.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: if (code == -1) "退出码 -1（等待记忆库响应超时，可稍后重试）" else "退出码 $code"
            return ToolOutcome(prefix + detail.take(1200), true)
        }

        return when (verb) {
            "store" -> {
                val text = MemoryRanking.normalizeContent(content)
                if (text.isEmpty()) return ToolOutcome("memory_save 需要提供 content（要记住的内容）", true)
                if (text.length > 4000) return ToolOutcome("记忆内容过长（${text.length} 字），请压缩到 4000 字以内。", true)
                val scopeRaw = scope.trim()
                val requested = when {
                    scopeRaw.isEmpty() -> MemoryScope.WORKSPACE
                    else -> MemoryScope.parseOrNull(scopeRaw) ?: return ToolOutcome(
                        "scope 取值非法：$scopeRaw。合法作用域为 global（全局）、workspace（工作区）、conversation（对话）。",
                        true,
                    )
                }
                if (requested == MemoryScope.CONVERSATION && conversationId.isEmpty()) {
                    return ToolOutcome("当前没有对话上下文，不能写入对话级记忆；请改用 workspace 或 global（全局需审批）。", true)
                }
                val kindRaw = kind.trim()
                if (kindRaw.isNotEmpty() && !MemoryRanking.isAllowedKind(kindRaw)) {
                    return ToolOutcome(
                        "kind 取值非法：$kindRaw。合法类型为 preference、fact、task、conclusion、experience、general。",
                        true,
                    )
                }
                val storedKind = MemoryRanking.normalizeKind(kind, text)
                val storedImportance = MemoryRanking.inferImportance(text, storedKind)
                val scopeKey = MemoryTierPolicy.scopeKey(requested, workspaceId, conversationId)
                val parent = MemoryTierPolicy.parentWorkspaceId(requested, workspaceId)
                val storageWorkspace = MemoryTierPolicy.storageWorkspaceId(requested, workspaceId)
                val sqlText = MemorySql.store(
                    text = text,
                    kind = storedKind,
                    importance = storedImportance,
                    workspaceId = storageWorkspace,
                    scope = requested,
                    scopeKey = scopeKey,
                    parentWorkspaceId = parent,
                )
                val (code, rows) = exec(sqlText)
                if (code != 0) return fail("记忆库操作失败：", code, rows)
                val row = rows.lastOrNull() ?: return ToolOutcome("写入成功，但没有返回记忆编号", false)
                val parts = row.split('\t', limit = 2)
                val newId = parts[0]
                val merged = parts.getOrNull(1) == "merged"
                val actionText = if (merged) {
                    "已与已有${requested.displayLabel}记忆 #$newId 合并强化"
                } else {
                    "已存入${requested.displayLabel}记忆 #$newId"
                }
                val hint = if (requested == MemoryScope.GLOBAL) "（已经用户批准）" else ""
                ToolOutcome(
                    "$actionText$hint（类型 $storedKind，重要度 ${String.format(Locale.US, "%.2f", storedImportance)}，PostgreSQL 向量库已保存）",
                )
            }

            "search" -> {
                val text = query.trim()
                if (text.isEmpty()) return ToolOutcome("memory_search(action=search) 需要提供 query（要检索的问题或关键词）", true)
                val kindFilter = MemoryRanking.normalizeKindFilter(kind)
                val vec = MemoryVector.literal(text)
                val sqlText = MemorySql.search(vec, kindFilter, workspaceId, conversationId)
                val (code, rows) = exec(sqlText, 90_000L)
                if (code != 0) return fail("记忆检索失败：", code, rows)
                val records = rows.mapNotNull { line ->
                    val parts = line.split('\t', limit = 9)
                    if (parts.size < 9) return@mapNotNull null
                    val recordId = parts[1].toLongOrNull() ?: return@mapNotNull null
                    val scopeWire = MemoryScope.parseOrNull(parts[0]) ?: MemoryScope.WORKSPACE
                    MemoryRecord(
                        id = recordId,
                        content = parts[8],
                        vectorScore = parts[2].toDoubleOrNull() ?: 0.0,
                        kind = parts[3].ifBlank { "fact" },
                        importance = parts[4].toDoubleOrNull() ?: 0.5,
                        createdAtMillis = parts[5].toLongOrNull() ?: 0L,
                        accessCount = parts[7].toIntOrNull() ?: 0,
                        lastAccessedMillis = parts[6].toLongOrNull() ?: 0L,
                        scope = scopeWire.wire,
                        scopeKey = when (scopeWire) {
                            MemoryScope.GLOBAL -> MemoryScope.GLOBAL_KEY
                            MemoryScope.WORKSPACE -> workspaceId
                            MemoryScope.CONVERSATION -> conversationId
                        },
                        parentWorkspaceId = if (scopeWire == MemoryScope.CONVERSATION) workspaceId else "",
                    )
                }
                val nowMillis = System.currentTimeMillis()
                val floor = minScore.coerceIn(0.0, 1.0)
                val retrieval = MemoryRanking.retrieve(
                    query = text,
                    candidates = records,
                    workspaceId = workspaceId,
                    conversationId = conversationId,
                    limit = count,
                    nowMillis = nowMillis,
                    minScore = floor,
                )
                WizardLogger.i("MemorySearch", retrieval.trace)
                if (retrieval.hits.isEmpty()) {
                    return ToolOutcome(
                        "没有找到相关记忆；可以降低 min_score 或换个关键词。\n" + retrieval.trace,
                    )
                }
                val body = retrieval.hits.joinToString("\n") { hit ->
                    val finalScore = String.format(Locale.US, "%.3f", hit.finalScore)
                    val vectorScore = String.format(Locale.US, "%.3f", hit.record.vectorScore)
                    "• [${hit.scope.displayLabel} · #${hit.record.id} · 综合 $finalScore · 向量 $vectorScore" +
                        " · ${hit.record.kind}] ${hit.record.content}"
                }
                ToolOutcome(
                    ("找到 ${retrieval.hits.size} 条相关记忆（按作用域配额与相关度排序）：\n" +
                        body + "\n" + retrieval.trace).take(outputLimit),
                )
            }

            "recent" -> {
                val sqlText = MemorySql.recent(workspaceId, conversationId, count)
                val (code, rows) = exec(sqlText)
                if (code != 0) return fail("记忆查询失败：", code, rows)
                if (rows.isEmpty()) return ToolOutcome("记忆库还是空的，可以先调用 memory_save 保存内容。")
                val nowSec = System.currentTimeMillis() / 1000L
                val text = rows.map { line ->
                    val parts = line.split('\t', limit = 6)
                    if (parts.size >= 6) {
                        val scopeLabel = MemoryScope.normalize(parts[0]).label
                        val minutes = ((nowSec - (parts[2].toLongOrNull() ?: nowSec)).coerceAtLeast(0L)) / 60L
                        "[$scopeLabel · #${parts[1]} · ${parts[3]} · ${minutes} 分钟前] ${parts[5]}"
                    } else {
                        line
                    }
                }.joinToString("\n")
                ToolOutcome("最近 ${rows.size} 条记忆：\n" + text.take(outputLimit))
            }

            "delete" -> {
                if (id <= 0L) return ToolOutcome("memory_review(action=delete) 需要提供有效的记忆编号 id", true)
                val sqlText = MemorySql.delete(id, workspaceId, conversationId)
                val (code, rows) = exec(sqlText)
                if (code != 0) return fail("删除记忆失败：", code, rows)
                if (rows.isEmpty()) ToolOutcome("没有找到编号为 $id 的记忆，或它不属于当前工作区。", true)
                else ToolOutcome("已删除记忆 #$id")
            }

            "status" -> {
                val sqlText = MemorySql.status(workspaceId, conversationId)
                val (code, rows) = exec(sqlText)
                if (code != 0) return fail("读取记忆状态失败：", code, rows)
                val parts = rows.lastOrNull()?.split('\t') ?: emptyList()
                val convCount = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                val wsCount = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                val globalCount = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                val pendingCount = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                val visibleCount = parts.getOrNull(4)?.toLongOrNull() ?: (convCount + wsCount + globalCount)
                val connectLine = "容器内连接：psql -h ${ContainerProvision.SOCKET_DIR} -p ${ContainerProvision.PGPORT} " +
                    "-U ${ContainerProvision.DB_USER} -d ${ContainerProvision.DATABASE}" +
                    "（仅本机 Unix socket 可用，外部不可连；本机受信任连接，未配置密码，不要在记忆或日志里记录口令）"
                ToolOutcome(
                    "容器记忆库已连接：PostgreSQL + pgvector。对话级 $convCount 条，工作区级 $wsCount 条，" +
                        "全局级 $globalCount 条；当前上下文可用 $visibleCount 条，待审批全局提升 $pendingCount 条。\n" +
                        connectLine,
                )
            }

            "pending" -> {
                val (code, rows) = exec(MemorySql.pendingPromotions(count))
                if (code != 0) return fail("读取待审批提升失败：", code, rows)
                if (rows.isEmpty()) return ToolOutcome("没有待审批的全局记忆提升。")
                val nowSec = System.currentTimeMillis() / 1000L
                val lines = rows.map { line ->
                    val parts = line.split('\t', limit = 5)
                    if (parts.size >= 5) {
                        val minutes = ((nowSec - (parts[3].toLongOrNull() ?: nowSec)).coerceAtLeast(0L)) / 60L
                        "• [#${parts[0]} · ${parts[1]} · 重要度 ${parts[2]} · ${minutes} 分钟前] ${parts[4]}"
                    } else {
                        line
                    }
                }.joinToString("\n")
                ToolOutcome(
                    "待审批的全局记忆提升（请让用户选择：批准写入全局 / 留在工作区 / 丢弃）：\n" +
                        lines + "\n处理时调用 memory_review 的 approve、keep_local 或 reject，并带上对应 id。",
                )
            }

            "approve", "keep_local" -> {
                if (id <= 0L) return ToolOutcome("memory_review(action=$verb) 需要提供待审批提升的编号 id", true)
                val (readCode, readRows) = exec(MemorySql.promotionRow(id), 30_000L)
                if (readCode != 0) return fail("读取待审批提升失败：", readCode, readRows)
                val parts = readRows.lastOrNull()?.split('\t', limit = 6) ?: emptyList()
                if (parts.size < 6) return ToolOutcome("没有找到编号为 $id 的待审批提升，可能已经处理。", true)
                val promotedKind = parts[1].ifBlank { "fact" }
                val promotedImportance = parts[2].toDoubleOrNull() ?: 0.5
                val promotedFrom = parts[4]
                val promotedContent = parts[5]
                val targetScope = if (verb == "approve") MemoryScope.GLOBAL else MemoryScope.WORKSPACE
                val scopeKey = if (targetScope == MemoryScope.GLOBAL) MemoryScope.GLOBAL_KEY else workspaceId
                val storageWorkspace = MemoryTierPolicy.storageWorkspaceId(targetScope, workspaceId)
                val storeText = MemorySql.store(
                    text = promotedContent,
                    kind = promotedKind,
                    importance = promotedImportance,
                    workspaceId = storageWorkspace,
                    scope = targetScope,
                    scopeKey = scopeKey,
                    promotedFrom = promotedFrom,
                )
                val (writeCode, writeRows) = exec(storeText)
                if (writeCode != 0) return fail("写入记忆失败：", writeCode, writeRows)
                val status = if (verb == "approve") "approved" else "local"
                val (updCode, updRows) = exec(MemorySql.updatePromotionStatus(id, status), 30_000L)
                if (updCode != 0) return fail("更新待审批状态失败：", updCode, updRows)
                val storedRow = writeRows.lastOrNull().orEmpty().split('\t', limit = 2)
                val newId = storedRow.firstOrNull().orEmpty().ifBlank { "?" }
                val merged = storedRow.getOrNull(1) == "merged"
                val actionText = if (merged) "已合并到${targetScope.displayLabel}记忆 #$newId" else "已写入${targetScope.displayLabel}记忆 #$newId"
                ToolOutcome("已处理待审批提升 #$id：$actionText。")
            }

            "reject" -> {
                if (id <= 0L) return ToolOutcome("memory_review(action=reject) 需要提供待审批提升的编号 id", true)
                val (code, rows) = exec(MemorySql.updatePromotionStatus(id, "rejected"), 30_000L)
                if (code != 0) return fail("丢弃待审批提升失败：", code, rows)
                if (rows.isEmpty()) ToolOutcome("没有找到编号为 $id 的待审批提升，可能已经处理。", true)
                else ToolOutcome("已丢弃待审批提升 #$id。")
            }

            else -> ToolOutcome(
                "不支持的 action：$action，可用 store / search / recent / status / pending / approve / keep_local / reject / delete；" +
                    "请按用途分别使用 memory_search、memory_save 或 memory_review",
                true,
            )
        }
    }

    override suspend fun memorySchemaTool(): ToolOutcome {
        if (!linux.isReady()) {
            return ToolOutcome("本地 Linux 环境还没装好，请先在「我的 → Linux 环境」里下载安装。", true)
        }
        if (!linux.ensureProvisioned()) {
            return ToolOutcome(
                "内置记忆库还没准备好：" + (linux.provisionError() ?: "请到「我的 → Linux 环境」查看状态并重试。"),
                true,
            )
        }

        suspend fun execSchema(sqlText: String, timeoutMs: Long = 60_000L): Pair<Int, List<String>> {
            val result = memoryDb.query(sqlText, tupleOnly = true, timeoutMs = timeoutMs)
            if (result.exitCode != 0) return result.exitCode to listOf(result.output.trim())
            return 0 to result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }

        val (colCode, colRows) = execSchema(MemorySql.schemaColumns())
        if (colCode != 0) {
            val detail = colRows.firstOrNull()?.ifBlank { "退出码 $colCode" } ?: "退出码 $colCode"
            return ToolOutcome("读取记忆表结构失败：" + detail.take(1200), true)
        }
        val (idxCode, idxRows) = execSchema(MemorySql.schemaIndexes())
        if (idxCode != 0) {
            val detail = idxRows.firstOrNull()?.ifBlank { "退出码 $idxCode" } ?: "退出码 $idxCode"
            return ToolOutcome("读取记忆表索引失败：" + detail.take(1200), true)
        }
        val (extCode, extRows) = execSchema(MemorySql.schemaExtensions())
        if (extCode != 0) {
            val detail = extRows.firstOrNull()?.ifBlank { "退出码 $extCode" } ?: "退出码 $extCode"
            return ToolOutcome("读取数据库扩展失败：" + detail.take(1200), true)
        }
        val (vecCode, vecRows) = execSchema(MemorySql.schemaVectorColumns())
        if (vecCode != 0) {
            val detail = vecRows.firstOrNull()?.ifBlank { "退出码 $vecCode" } ?: "退出码 $vecCode"
            return ToolOutcome("读取向量列信息失败：" + detail.take(1200), true)
        }

        val columns = colRows.mapNotNull(MemorySchemaReport::parseColumn)
        val indexes = idxRows.mapNotNull(MemorySchemaReport::parseIndex)
        val extensions = extRows.mapNotNull(MemorySchemaReport::parseExtension)
        val vectors = vecRows.mapNotNull(MemorySchemaReport::parseVector)
        if (columns.isEmpty()) {
            return ToolOutcome("查询成功，但没有读取到记忆表的列定义；请确认记忆库已完成初始化。", true)
        }
        return ToolOutcome(MemorySchemaReport.format(columns, indexes, extensions, vectors))
    }

    private fun inbox() = AttachmentInbox(File(appContext.filesDir, "attachments"))

    /** 会话标识只取末尾片段用于诊断输出；不展示完整标识，避免泄露会话编号 */
    private fun sessionTag(conv: String): String =
        if (conv.isBlank() || conv == "default") "default" else conv.takeLast(8)

    private val imageEncoder = AndroidImageEncoder()

    private val videoSupport = AndroidVideoSupport()

    /** 取当前会话收件箱里的指定附件；找不到返回 null */
    suspend fun attachmentRecord(id: String): AttachmentRecord? = inbox().get(currentTaskId(), id)

    /** 收件箱记录缺失时，按历史消息引用构建影子占位记录；都查不到返回 null */
    suspend fun resolveRecord(id: String): AttachmentRecord? = resolveResolved(id)?.record

    /** 解析记录并标注命中来源：收件箱、本轮引用、历史影子或切片产物；同时标注原件是否存在 */
    private suspend fun resolveResolved(id: String): ResolvedAttachment? {
        val conv = currentTaskId()
        return AttachmentResolver(inbox()).resolve(id, conv, turnRefs.visibleTo(conv), shadowRefs(conv))
    }

    /** 列出当前会话收件箱记录，并补上本轮内存引用与历史消息影子项 */
    suspend fun listRecords(): List<AttachmentRecord> = listResolved().map { it.record }

    /** 列出记录并标注命中来源与原件存在性，供列表/详情诊断输出 */
    private suspend fun listResolved(): List<ResolvedAttachment> {
        val conv = currentTaskId()
        return AttachmentResolver(inbox()).list(conv, turnRefs.visibleTo(conv), shadowRefs(conv))
    }

    /** 取当前会话收件箱里的切片记录；查不到返回 null */
    suspend fun sliceRecord(id: String): SliceRecord? =
        SliceStore(inbox().inboxRoot(currentTaskId())).get(id)

    /**
     * 按编号取可编码记录：先查收件箱原件，再查本会话已生成的切片产物。
     * 切片记录合成为图像附件记录，供多模态编码链路按切片 id 读取派生图。
     */
    suspend fun recordFor(id: String): AttachmentRecord? {
        inbox().get(currentTaskId(), id)?.let { return it }
        val slice = sliceRecord(id) ?: return null
        return slice.asAttachmentRecord(currentTaskId())
    }

    /**
     * 把给定附件中的图像解码编码为初始上下文媒体：普通图给整图概览，长图给可读首屏预览；
     * 切片 id 读取对应派生图，非图像或损坏项跳过。
     */
    suspend fun encodeImages(records: List<AttachmentRecord>): List<EncodedMedia> {
        val conv = currentTaskId()
        val root = inbox().inboxRoot(conv)
        val store = SliceStore(root)
        return records.mapNotNull { record ->
            if (record.mainType != AttachmentType.IMAGE) return@mapNotNull null
            val slice = store.get(record.id)
            if (slice != null) {
                encodeSliceFile(slice, root, MediaTier.SLICE)
            } else {
                imageEncoder.encodeInitial(record, root)
            }
        }
    }

    /** 按切片记录读取派生图并编码，补齐源图坐标与缩放映射；文件缺失或损坏返回 null */
    private fun encodeSliceFile(slice: SliceRecord, root: File, tier: MediaTier): EncodedMedia? {
        val source = File(root, slice.relativePath)
        if (!source.isFile) return null
        val media = imageEncoder.encodeStoredFile(source, slice.id, slice.sourceOriginalName, tier) ?: return null
        return media.copy(
            width = slice.effectiveOutputWidth,
            height = slice.effectiveOutputHeight,
            tier = tier,
            mapping = slice.mapping(),
            sourceAttachmentId = slice.sourceAttachmentId,
            sliceIndex = slice.index,
            totalBlocks = slice.totalBlocks,
            planTag = slice.planTag,
        )
    }

    private sealed class RectPlanResult {
        data class Ok(
            val output: ImageEncodingPolicy.OutputPlan,
            val warning: String?,
        ) : RectPlanResult()

        data class Failure(val message: String) : RectPlanResult()
    }

    private data class SliceBuildSpec(
        val index: Int,
        val globalIndex: Int,
        val rect: PixelRect,
        val overlapTop: Int,
        val overlapBottom: Int,
        val sliceId: String,
        val output: ImageEncodingPolicy.OutputPlan,
        val warning: String?,
    )

    /** 校验单块像素与可读性并生成输出计划；不可读或超限时返回可读失败原因 */
    private fun planForRect(
        rect: PixelRect,
        label: String,
        sourceWidth: Int,
        sourceHeight: Int,
    ): RectPlanResult {
        if (!SlicePlan.withinPixelLimit(rect)) {
            return RectPlanResult.Failure(
                "$label ${rect.width}x${rect.height} 超出单块像素上限 ${SlicePlan.MAX_SLICE_PIXELS}；" +
                    "请缩小区域，或改用 block_height 自动分块查看（当前原图 ${sourceWidth}x${sourceHeight}）。",
            )
        }
        val out = ImageEncodingPolicy.planOutput(rect.width, rect.height, ImageEncodingPolicy.MAX_LONG_EDGE)
        val check = ImageEncodingPolicy.readabilityCheck(rect.width, rect.height, out)
        if (!check.ok) {
            return RectPlanResult.Failure(
                "$label（原图坐标 (${rect.x}, ${rect.y}) ${rect.width}x${rect.height}，原图 ${sourceWidth}x${sourceHeight}）" +
                    "可读性校验未通过：${check.issue}",
            )
        }
        return RectPlanResult.Ok(out, check.warning)
    }

    /** 视频/音频元数据探测：先应用内解析 MP4/MKV，失败时用 Android 媒体探测兜底；都失败保留原因 */
    private fun probeMedia(source: File): VideoMetadata {
        val pure = VideoProbe.inspect(source)
        if (pure.parsed) return pure
        val platform = runCatching { videoSupport.probe(source) }.getOrNull()
        if (platform != null && platform.parsed) {
            val reason = pure.error.ifBlank { "应用内解析未识别该容器" }.replace("\n", " ").take(160)
            return platform.copy(
                note = "应用内解析未成功（" + reason + "），已改用 Android 媒体探测兜底。",
                errorCode = "",
                error = "",
            )
        }
        return if (pure.errorCode.isNotBlank() || pure.error.isNotBlank()) {
            pure
        } else {
            VideoMetadata(
                errorCode = "ERR_CORRUPT",
                error = "未读取到时长、分辨率或轨道信息（文件可能损坏或格式不受支持）",
            )
        }
    }

    /** 音频元数据与 ASR 状态说明；未解析时明确标注，不声称已转写 */
    private fun audioMetadataLines(meta: VideoMetadata): List<String> {
        if (!meta.parsed) {
            return listOf(
                "音频元数据：未解析（" + meta.error.ifBlank { "未读取到时长或编码信息" } + "）",
                "音频转写（ASR）：依赖未就绪，当前未提供；不会生成虚假转写。",
            )
        }
        val parser = when (meta.source) {
            "pure" -> "应用内解析"
            "android" -> "Android 媒体探测"
            else -> meta.source.ifBlank { "未知" }
        }
        val codec = meta.audioTracks.firstOrNull()?.codec?.ifBlank { null } ?: meta.videoCodec.ifBlank { "未知" }
        val lines = mutableListOf<String>()
        lines += "音频元数据：容器 " + meta.container.ifBlank { "未知" } +
            " · 时长 " + VideoView.formatDurationWithSeconds(meta.durationMs) +
            " · 编码 " + codec +
            " · 音轨 " + meta.audioTracks.size + " 条" +
            " · 解析方式 " + parser
        if (meta.note.isNotBlank()) lines += "元数据说明：" + meta.note
        lines += "音频转写（ASR）：依赖未就绪，当前未提供；不会生成虚假转写。"
        return lines
    }

    /** 字幕状态说明；只有真正提取到文本才说已提取，图形字幕/无字幕明确标注 */
    private fun subtitleStatusLine(meta: VideoMetadata, extraction: SubtitleExtraction?, persisted: Boolean): String {
        if (extraction == null) {
            return if (meta.subtitleTracks.isEmpty()) {
                "软字幕：无软字幕轨（外挂 srt 请作为文本附件发送；音频转写依赖 ASR，未就绪）"
            } else {
                "软字幕：检测到 " + meta.subtitleTracks.size + " 条字幕轨，尚未提取；可用 attachment_extract 提取文本。"
            }
        }
        if (!extraction.text.isNullOrBlank()) {
            val where = if (persisted) "已保存为 subtitle_text 产物" else "尚未保存为 subtitle_text 产物，可用 attachment_extract 生成"
            return "软字幕文本：已提取 " + extraction.lineCount + " 行（轨道 " + extraction.trackCodec +
                "，共 " + extraction.tracksFound + " 条字幕轨）；" + where + "。"
        }
        return "软字幕：" + extraction.note.ifBlank { "未提取到字幕文本" }
    }

    private fun subtitleChannelState(meta: VideoMetadata, extraction: SubtitleExtraction?): String = when {
        !extraction?.text.isNullOrBlank() -> "✔（已提取 " + extraction.lineCount + " 行文字）"
        meta.subtitleTracks.isEmpty() -> "✘（无软字幕轨）"
        extraction != null && !extraction.supported -> "✘（图形或不支持格式）"
        else -> "✘（尚未提取，用 attachment_extract）"
    }

    private fun subtitleAvailable(extraction: SubtitleExtraction?): Boolean = !extraction?.text.isNullOrBlank()

    /** 抽帧台账：单位为帧数，缺口提示按 cursor 重取；冻结不依赖固定视频时长 */
    private fun frameLedgerLines(store: VideoFrameStore, sourceId: String): List<String> {
        val frames = store.bySource(sourceId)
        if (frames.isEmpty()) {
            return listOf("抽帧台账：尚未抽帧（用 video_frames 按时间间隔抽取画面帧；此处单位为帧数）。")
        }
        return frames.groupBy { it.planTag to it.totalFrames }.map { (key, items) ->
            val (tag, total) = key
            val coverage = SliceLedger.coverage(total, items.map { it.index })
            val gap = if (!coverage.complete) "（缺口把 cursor 设为起始帧序号-1 用 video_frames 重取）" else ""
            "抽帧台账（计划 " + tag.ifBlank { "旧记录" } + "）：共 " + total + " 帧 · 已返回 " +
                coverage.deliveredRanges + "（" + coverage.delivered.size + "/" + total + " 帧）· 尚未返回 " +
                coverage.missingRanges + gap
        }
    }

    private fun deliveredFrameCount(store: VideoFrameStore, sourceId: String): Int =
        store.bySource(sourceId).map { it.id }.distinct().size

    /**
     * 图片类工具的统一入口检查：当前模型已知不支持多模态看图时直接拒绝，
     * 不执行切片/抽帧/编码，也不改用 OCR 兜底。
     */
    private fun visionRefusal(): ToolOutcome? =
        VisionSupport.currentToolRefusal()?.let { ToolOutcome(it, true, visionRefused = true) }

    override suspend fun imageSlice(
        id: String,
        region: PixelRect?,
        blockHeight: Int,
        overlapY: Int,
        cursor: Int,
        limit: Int,
    ): ToolOutcome {
        visionRefusal()?.let { return it }
        val conv = currentTaskId()
        val record = resolveRecord(id)
            ?: return ToolOutcome("未找到附件编号 $id；请先用 attachment_list 查看当前会话的附件。", true)
        if (record.missing) {
            return ToolOutcome("该附件是历史引用，收件箱记录缺失，无法切片：${record.missingReason}。$missingActionHint", true)
        }
        if (record.mainType != AttachmentType.IMAGE) {
            return ToolOutcome("编号 $id 不是图片附件，image_slice 仅支持图片。", true)
        }
        val root = inbox().inboxRoot(conv)
        val store = SliceStore(root)
        val info = imageEncoder.probe(record, root)
            ?: return ToolOutcome(
                "无法读取原图尺寸，原件可能损坏或格式不支持区域解码：${record.originalName}。",
                true,
            )
        val sourceWidth = info.sourceWidth
        val sourceHeight = info.sourceHeight
        val isRegion = region != null
        val planTag: String
        val totalBlocks: Int
        val blockHeightUsed: Int
        val overlapUsed: Int
        val pageSpecs = mutableListOf<SliceBuildSpec>()
        var nextCursor = 0

        if (isRegion) {
            val rect = region
            SlicePlan.validateRegion(rect, sourceWidth, sourceHeight)?.let { error ->
                return ToolOutcome("$error 当前原图尺寸：${sourceWidth}x${sourceHeight}。", true)
            }
            planTag = "roi"
            totalBlocks = 1
            blockHeightUsed = rect.height
            overlapUsed = 0
            when (val plan = planForRect(rect, "ROI", sourceWidth, sourceHeight)) {
                is RectPlanResult.Failure -> return ToolOutcome(plan.message, true)
                is RectPlanResult.Ok -> pageSpecs += SliceBuildSpec(
                    index = 1,
                    globalIndex = 0,
                    rect = rect,
                    overlapTop = 0,
                    overlapBottom = 0,
                    sliceId = "${record.id}-roi-${rect.x}-${rect.y}-${rect.width}x${rect.height}",
                    output = plan.output,
                    warning = plan.warning,
                )
            }
        } else {
            if (cursor < 0) return ToolOutcome("cursor 不能为负数：当前 cursor=$cursor。", true)
            if (limit < 0) {
                return ToolOutcome("limit 不能为负数：当前 limit=$limit；不传或传 0 表示返回全部剩余切片。", true)
            }
            val resolvedBlockHeight = if (blockHeight <= SlicePlan.AUTO_BLOCK_HEIGHT) {
                SlicePlan.recommendedBlockHeight(sourceWidth, sourceHeight, overlapY)
            } else {
                blockHeight
            }
            SlicePlan.validateTileParams(resolvedBlockHeight, overlapY)?.let { error ->
                return ToolOutcome("切分参数非法：$error；当前块高 $resolvedBlockHeight，重叠 $overlapY。", true)
            }
            val rects = SlicePlan.tileRects(sourceWidth, sourceHeight, resolvedBlockHeight, overlapY)
            if (rects.isEmpty()) return ToolOutcome("图片尺寸为 0，无法切片。", true)
            if (rects.size > SlicePlan.MAX_SLICES) {
                return ToolOutcome(
                    "按当前参数会生成 ${rects.size} 块，超过单图上限 ${SlicePlan.MAX_SLICES}；请增大 block_height 或缩小切分范围。",
                    true,
                )
            }
            totalBlocks = rects.size
            blockHeightUsed = resolvedBlockHeight
            overlapUsed = overlapY
            planTag = SlicePlan.planTag(resolvedBlockHeight, overlapY)
            if (cursor >= totalBlocks) {
                val delivered = store.bySource(record.id)
                    .filter { it.planTag == planTag }
                    .map { it.index }
                val coverage = SliceLedger.coverage(totalBlocks, delivered)
                val ledger = "切片台账（计划 $planTag，共 $totalBlocks 块）：累计已返回 ${coverage.deliveredRanges}" +
                    "（${coverage.delivered.size}/$totalBlocks 块）；尚未返回 ${coverage.missingRanges}。"
                val tail = if (coverage.complete) {
                    ""
                } else {
                    "\n尚有 ${coverage.missing.size} 块未返回：第 ${coverage.missingRanges} 块；" +
                        "请把 cursor 设为起始块序号-1 继续取回。"
                }
                return ToolOutcome(
                    "切片已到末尾：原图 ${sourceWidth}x${sourceHeight}，块高 $resolvedBlockHeight，重叠 $overlapY，" +
                        "共 $totalBlocks 块；cursor=$cursor 已到达或越过末尾。\n" + ledger + tail +
                        "\n注意：已返回记录不等于这些块的图像仍在当前上下文（上下文压缩或截断后旧轮次图像可能滑出）；如需复核已读内容，" +
                        "请按 cursor 重新取回对应块后再核对。",
                    false,
                )
            }
            val remainingForPage = totalBlocks - cursor
            val pageSize = if (limit <= 0) remainingForPage else limit
            val end = if (pageSize >= remainingForPage) totalBlocks else cursor + pageSize
            nextCursor = end
            for (globalIndex in cursor until end) {
                val rect = rects[globalIndex]
                when (val plan = planForRect(rect, "第 ${globalIndex + 1} 块", sourceWidth, sourceHeight)) {
                    is RectPlanResult.Failure -> return ToolOutcome(plan.message, true)
                    is RectPlanResult.Ok -> {
                        val (overlapTop, overlapBottom) = SlicePlan.overlapInfo(globalIndex, totalBlocks, overlapY)
                        pageSpecs += SliceBuildSpec(
                            index = globalIndex + 1,
                            globalIndex = globalIndex,
                            rect = rect,
                            overlapTop = overlapTop,
                            overlapBottom = overlapBottom,
                            sliceId = "${record.id}-$planTag-b${globalIndex + 1}",
                            output = plan.output,
                            warning = plan.warning,
                        )
                    }
                }
            }
        }

        val sliceDir = File(root, "slices/${record.id}")
        val mediaForTurn = mutableListOf<EncodedMedia>()
        val recordsToStore = mutableListOf<SliceRecord>()
        val pendingFiles = mutableListOf<Pair<File, ByteArray>>()
        val lines = mutableListOf<String>()
        var totalBytes = 0L

        for (spec in pageSpecs) {
            val file = File(sliceDir, "${spec.sliceId}.jpg")
            val existing = store.get(spec.sliceId)
            val cached = existing != null && file.isFile &&
                existing.x == spec.rect.x && existing.y == spec.rect.y &&
                existing.width == spec.rect.width && existing.height == spec.rect.height &&
                existing.sourceWidth == sourceWidth && existing.sourceHeight == sourceHeight &&
                existing.effectiveOutputWidth == spec.output.width &&
                existing.effectiveOutputHeight == spec.output.height

            val media: EncodedMedia
            val bytes: ByteArray
            if (cached) {
                bytes = file.readBytes()
                media = EncodedMedia(
                    id = spec.sliceId,
                    originalName = record.originalName,
                    mimeType = existing.mime.ifBlank { ImageEncodingPolicy.OUTPUT_MIME },
                    base64 = Base64.getEncoder().encodeToString(bytes),
                    kind = MediaKind.IMAGE,
                    width = existing.effectiveOutputWidth,
                    height = existing.effectiveOutputHeight,
                    tier = MediaTier.SLICE,
                    mapping = existing.mapping(),
                    sourceAttachmentId = record.id,
                    sliceIndex = spec.index,
                    totalBlocks = totalBlocks,
                    planTag = planTag,
                )
                recordsToStore += existing.copy(
                    overlapTop = spec.overlapTop,
                    overlapBottom = spec.overlapBottom,
                    totalBlocks = totalBlocks,
                    planTag = planTag,
                )
            } else {
                when (val result = imageEncoder.encodeRegion(
                    record = record,
                    inboxRoot = root,
                    rect = spec.rect,
                    tier = MediaTier.SLICE,
                    mediaId = spec.sliceId,
                    sourceName = record.originalName,
                    expectedOutput = spec.output,
                    info = info,
                )) {
                    is RegionEncodeResult.Failure -> {
                        return ToolOutcome(
                            "${if (isRegion) "ROI" else "第 ${spec.index} 块"}编码失败：${result.reason}",
                            true,
                        )
                    }
                    is RegionEncodeResult.Success -> {
                        media = result.media.copy(
                            sourceAttachmentId = record.id,
                            sliceIndex = spec.index,
                            totalBlocks = totalBlocks,
                            planTag = planTag,
                        )
                        bytes = result.bytes
                        pendingFiles += file to bytes
                        recordsToStore += SliceRecord(
                            id = media.id,
                            sourceAttachmentId = record.id,
                            sourceMessageId = record.messageId,
                            sourceOriginalName = record.originalName,
                            index = spec.index,
                            x = spec.rect.x,
                            y = spec.rect.y,
                            width = spec.rect.width,
                            height = spec.rect.height,
                            overlapTop = spec.overlapTop,
                            overlapBottom = spec.overlapBottom,
                            sourceWidth = sourceWidth,
                            sourceHeight = sourceHeight,
                            mime = media.mimeType,
                            size = bytes.size.toLong(),
                            relativePath = file.relativeTo(root).path,
                            createdAt = System.currentTimeMillis(),
                            outputWidth = media.width,
                            outputHeight = media.height,
                            scale = spec.output.scale,
                            planTag = planTag,
                            totalBlocks = totalBlocks,
                        )
                    }
                }
            }
            totalBytes += bytes.size
            if (totalBytes > SlicePlan.MAX_TOTAL_BYTES) {
                return ToolOutcome(
                    "本页切片总字节超出上限 ${SlicePlan.MAX_TOTAL_BYTES}，请缩小区域或减少 limit 分批读取。",
                    true,
                )
            }
            mediaForTurn += media
            val warningNote = spec.warning?.let { " · 注意：$it" } ?: ""
            lines += "- [${spec.sliceId}] 第 ${spec.index} 块 · 原图坐标 (${spec.rect.x}, ${spec.rect.y}) " +
                "${spec.rect.width}x${spec.rect.height} → 输出 ${media.width}x${media.height} · " +
                "scale ${ImageEncodingPolicy.formatScale(spec.output.scale)} · " +
                "上重叠 ${spec.overlapTop}px / 下重叠 ${spec.overlapBottom}px · " +
                "${formatBytes(bytes.size.toLong())} · ${media.mimeType}$warningNote"
        }

        if (pendingFiles.isNotEmpty()) sliceDir.mkdirs()
        pendingFiles.forEach { (file, bytes) -> file.writeBytes(bytes) }
        store.upsertAll(recordsToStore)

        val header = if (isRegion) {
            val rect = region
            "ROI 裁剪完成：原图 ${sourceWidth}x${sourceHeight}，请求区域 (${rect.x}, ${rect.y}) ${rect.width}x${rect.height}；" +
                "输出 ${mediaForTurn.firstOrNull()?.width ?: 0}x${mediaForTurn.firstOrNull()?.height ?: 0}，scale " +
                ImageEncodingPolicy.formatScale(pageSpecs.first().output.scale) + "。"
        } else {
            val firstIndex = pageSpecs.first().index
            val lastIndex = pageSpecs.last().index
            val remaining = totalBlocks - nextCursor
            "长图切片完成：原图 ${sourceWidth}x${sourceHeight}，块高 $blockHeightUsed，重叠 $overlapUsed，总 $totalBlocks 块；" +
                "本次取回第 $firstIndex-$lastIndex 块（cursor=$cursor，next_cursor=$nextCursor，剩余 $remaining 块），" +
                "随本次请求附带 ${mediaForTurn.size} 张图像。"
        }
        val notes = mutableListOf<String>()
        notes += "坐标均为原图像素；输出坐标换算回原图：source_x = x / scale + 原图区域 x，source_y = y / scale + 原图区域 y（scale 见各块）。"
        if (isRegion) {
            pageSpecs.firstOrNull()?.warning?.let { notes += "可读性提示：$it" }
        } else {
            val deliveredIndices = store.bySource(record.id)
                .filter { it.planTag == planTag }
                .map { it.index }
            val coverage = SliceLedger.coverage(totalBlocks, deliveredIndices)
            val firstIndex = pageSpecs.first().index
            val lastIndex = pageSpecs.last().index
            notes += "切片台账（计划 $planTag，共 $totalBlocks 块）：累计已返回 ${coverage.deliveredRanges}" +
                "（${coverage.delivered.size}/$totalBlocks 块）；尚未返回 ${coverage.missingRanges}。"
            notes += "本次请求实际附带的切片图像：第 $firstIndex-$lastIndex 块（${mediaForTurn.size} 张）；已取消单轮图片张数限制，" +
                "上下文压缩或截断前这些图像都会随请求发送。台账记录的是“工具" +
                "已返回过哪些块”，不等于“你当前可见或已读”；请以实际附带的图像为准，有缺口的块按 cursor=起始块序号-1 " +
                "重新取回后再阅读，回答前可用 attachment_inspect 核对缺口。"
            if (coverage.complete) {
                notes += "工具已返回全部 $totalBlocks 块；若无法确认早期块已读或已不在当前上下文，请按 cursor=0 等重新取回对应块复核后再作答。"
            }
            notes += "当前未接入文字行边界检测，切片边界可能落在行附近；重叠区用于避免跨片漏字。"
            if (nextCursor < totalBlocks) {
                notes += "还有 ${totalBlocks - nextCursor} 块未返回；继续读取请再次调用 image_slice：id=\"$id\"，" +
                    "block_height=$blockHeightUsed，overlap=$overlapUsed，cursor=$nextCursor。"
            }
        }
        notes += "以上 ${mediaForTurn.size} 张切片图像已直接随本次工具结果发送给你，请直接查看图像内容；读图不需要文字识别组件，也不要到容器里寻找文字识别组件或重复切图。"

        WizardLogger.d(
            "ImageSlice",
            "会话 …${sessionTag(conv)} 附件 ${record.id} 原图 ${sourceWidth}x${sourceHeight} " +
                (if (region != null) "ROI (${region.x},${region.y}) ${region.width}x${region.height}"
                else "tile block=$blockHeightUsed overlap=$overlapUsed cursor=$cursor limit=$limit total=$totalBlocks") +
                " 返回 ${mediaForTurn.size} 张：${mediaForTurn.joinToString(";") { "${it.id}/${it.width}x${it.height}/${it.base64.length}b" }} " +
                (if (region != null) "" else "累计已返回 ${store.bySource(record.id).filter { it.planTag == planTag }.map { it.index }.distinct().sorted()}"),
        )
        return ToolOutcome(
            header + "\n" + lines.joinToString("\n") + "\n" + notes.joinToString("\n"),
            false,
            mediaForTurn,
        )
    }

    override suspend fun videoFrames(
        id: String,
        intervalSeconds: Int,
        startSeconds: Int,
        endSeconds: Int,
        cursor: Int,
        limit: Int,
    ): ToolOutcome {
        visionRefusal()?.let { return it }
        val conv = currentTaskId()
        val record = resolveRecord(id)
            ?: return ToolOutcome("未找到附件编号 $id；请先用 attachment_list 查看当前会话的附件。", true)
        if (record.missing) {
            return ToolOutcome("该附件是历史引用，收件箱记录缺失，无法抽帧：${record.missingReason}。$missingActionHint", true)
        }
        if (record.mainType != AttachmentType.VIDEO) {
            return ToolOutcome("编号 $id 不是视频附件，video_frames 仅支持视频；图片请用 image_slice。", true)
        }
        val root = inbox().inboxRoot(conv)
        val source = File(root, record.relativePath)
        if (!source.isFile) return ToolOutcome("视频原件不存在，无法抽帧：${record.originalName}。", true)
        val mediaMeta = probeMedia(source)
        if (!mediaMeta.parsed) {
            return ToolOutcome(
                "视频元数据未解析成功（" + mediaMeta.errorCode.ifBlank { "ERR_CORRUPT" } + "）：" +
                    mediaMeta.error.ifBlank { "未读取到时长或分辨率" } + "\n" +
                    "建议：先用 attachment_inspect 查看元数据与失败原因；若为应用内不支持的容器，确认 Android 媒体探测是否可用；仍失败请转为 MP4 后重试。",
                true,
            )
        }
        if (cursor < 0) return ToolOutcome("cursor 不能为负数：当前 cursor=$cursor。", true)
        if (limit < 0) {
            return ToolOutcome("limit 不能为负数：当前 limit=$limit；不传或传 0 表示返回全部剩余帧。", true)
        }
        val planned = when (val result = VideoFramePlan.plan(mediaMeta.durationMs, intervalSeconds, startSeconds, endSeconds)) {
            is FramePlanResult.Error -> return ToolOutcome(result.message, true)
            is FramePlanResult.Ok -> result.plan
        }
        val totalFrames = planned.totalFrames
        val store = VideoFrameStore(root)
        if (cursor >= totalFrames) {
            val delivered = store.bySource(record.id).filter { it.planTag == planned.planTag }.map { it.index }
            val coverage = SliceLedger.coverage(totalFrames, delivered)
            val tail = if (coverage.complete) {
                ""
            } else {
                "\n尚有 ${coverage.missing.size} 帧未返回：第 ${coverage.missingRanges} 帧；请把 cursor 设为起始帧序号-1 继续取回。"
            }
            return ToolOutcome(
                "抽帧已到末尾：视频时长 " + VideoView.formatDuration(mediaMeta.durationMs) + "，计划 " + planned.label() +
                    "（" + planned.planTag + "），共 $totalFrames 帧；cursor=$cursor 已到达或越过末尾。\n" +
                    "帧台账（计划 " + planned.planTag + "，共 $totalFrames 帧）：累计已返回 " + coverage.deliveredRanges +
                    "（" + coverage.delivered.size + "/$totalFrames 帧）；尚未返回 " + coverage.missingRanges + "。" + tail +
                    "\n注意：已返回记录不等于这些帧仍在当前上下文；需要复核时按 cursor 重新取回。",
                false,
            )
        }
        val remainingForPage = totalFrames - cursor
        val pageSize = if (limit <= 0) remainingForPage else limit
        val requestedEnd = if (pageSize >= remainingForPage) totalFrames else cursor + pageSize
        val frameDir = File(root, "frames/${record.id}")
        val mediaForTurn = mutableListOf<EncodedMedia>()
        val recordsToStore = mutableListOf<VideoFrameRecord>()
        val pendingFiles = mutableListOf<Pair<File, ByteArray>>()
        val lines = mutableListOf<String>()
        var totalBytes = 0L
        var nextCursor = cursor
        for (slot in planned.slots) {
            if (slot.index <= cursor || slot.index > requestedEnd) continue
            val frameId = record.id + "-vf-" + planned.planTag + "-f" + slot.index
            val frameFile = File(frameDir, frameId + ".jpg")
            val existing = store.get(frameId)
            val cached = existing != null && frameFile.isFile &&
                existing.timestampMs == slot.timestampMs &&
                existing.totalFrames == totalFrames &&
                existing.planTag == planned.planTag
            val bytes: ByteArray
            val width: Int
            val height: Int
            val media: EncodedMedia
            if (cached && existing != null) {
                bytes = frameFile.readBytes()
                if (totalBytes + bytes.size > SlicePlan.MAX_TOTAL_BYTES && mediaForTurn.isNotEmpty()) break
                width = existing.width
                height = existing.height
                media = EncodedMedia(
                    id = frameId,
                    originalName = record.originalName,
                    mimeType = existing.mime.ifBlank { "image/jpeg" },
                    base64 = Base64.getEncoder().encodeToString(bytes),
                    kind = MediaKind.IMAGE,
                    width = width,
                    height = height,
                    tier = MediaTier.SLICE,
                    sourceAttachmentId = record.id,
                    planTag = planned.planTag,
                    frameIndex = slot.index,
                    totalFrames = totalFrames,
                    videoTimestampMs = slot.timestampMs,
                )
                recordsToStore += existing.copy(width = width, height = height)
            } else {
                when (val result = videoSupport.extractFrame(source, slot.timestampMs, ImageEncodingPolicy.MAX_LONG_EDGE)) {
                    is AndroidFrameResult.Failure -> {
                        val done = mediaForTurn.size
                        return ToolOutcome(
                            "第 " + slot.index + "/$totalFrames 帧（时间戳 " + VideoView.formatTimestamp(slot.timestampMs) +
                                "）抽帧失败：" + result.reason + "。" +
                                (if (done > 0) {
                                    "本页已成功抽取的 " + done + " 帧不会落盘，请调整范围或转换编码后重试。"
                                } else {
                                    "请确认视频编码受 Android 平台支持，或转为 H.264 MP4 后重试。"
                                }),
                            true,
                        )
                    }
                    is AndroidFrameResult.Success -> {
                        bytes = result.bytes
                        if (totalBytes + bytes.size > SlicePlan.MAX_TOTAL_BYTES && mediaForTurn.isNotEmpty()) break
                        width = result.width
                        height = result.height
                        media = EncodedMedia(
                            id = frameId,
                            originalName = record.originalName,
                            mimeType = "image/jpeg",
                            base64 = Base64.getEncoder().encodeToString(bytes),
                            kind = MediaKind.IMAGE,
                            width = width,
                            height = height,
                            tier = MediaTier.SLICE,
                            sourceAttachmentId = record.id,
                            planTag = planned.planTag,
                            frameIndex = slot.index,
                            totalFrames = totalFrames,
                            videoTimestampMs = slot.timestampMs,
                        )
                        pendingFiles += frameFile to bytes
                        recordsToStore += VideoFrameRecord(
                            id = frameId,
                            sourceAttachmentId = record.id,
                            sourceMessageId = record.messageId,
                            sourceOriginalName = record.originalName,
                            index = slot.index,
                            timestampMs = slot.timestampMs,
                            totalFrames = totalFrames,
                            intervalMs = planned.intervalMs,
                            planTag = planned.planTag,
                            width = width,
                            height = height,
                            mime = "image/jpeg",
                            size = bytes.size.toLong(),
                            relativePath = frameFile.relativeTo(root).path,
                            createdAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
            totalBytes += bytes.size
            mediaForTurn += media
            nextCursor = slot.index
            lines += "- [" + frameId + "] 第 " + slot.index + "/$totalFrames 帧 · 时间戳 " +
                VideoView.formatTimestamp(slot.timestampMs) + "（第 " + String.format(Locale.ROOT, "%.1f", slot.timestampMs / 1000.0) +
                " 秒） · 输出 " + width + "x" + height + " · " + formatBytes(bytes.size.toLong()) + " · image/jpeg"
        }
        if (mediaForTurn.isEmpty()) {
            return ToolOutcome("计划范围内没有可抽取的帧（cursor=$cursor，计划总帧数 $totalFrames）。", true)
        }
        if (pendingFiles.isNotEmpty()) frameDir.mkdirs()
        pendingFiles.forEach { (file, bytes) -> file.writeBytes(bytes) }
        store.upsertAll(recordsToStore)
        val firstIndex = mediaForTurn.first().frameIndex
        val lastIndex = mediaForTurn.last().frameIndex
        val remaining = totalFrames - nextCursor
        val header = "视频抽帧完成：视频「" + record.originalName + "」，容器 " + mediaMeta.container.ifBlank { "未知" } +
            "，时长 " + VideoView.formatDuration(mediaMeta.durationMs) + "；计划 " + planned.label() +
            "（" + planned.planTag + "），共 $totalFrames 帧；本次取回第 $firstIndex-$lastIndex 帧" +
            "（cursor=$cursor，next_cursor=$nextCursor，剩余 $remaining 帧），随本次请求附带 " + mediaForTurn.size + " 张图像。"
        val deliveredIndices = store.bySource(record.id).filter { it.planTag == planned.planTag }.map { it.index }
        val coverage = SliceLedger.coverage(totalFrames, deliveredIndices)
        val notes = mutableListOf<String>()
        notes += "帧时间戳均为源视频时间轴（毫秒精度）；抽帧图像已按长边上限缩放编码为 JPEG，不包含字幕烧录。"
        notes += "帧台账（计划 " + planned.planTag + "，共 $totalFrames 帧）：累计已返回 " + coverage.deliveredRanges +
            "（" + coverage.delivered.size + "/$totalFrames 帧）；尚未返回 " + coverage.missingRanges + "。" +
            "此处的“帧”是时间采样帧数，不是图片张数或文本行数。"
        notes += "本次请求实际附带的抽帧图像：第 $firstIndex-$lastIndex 帧（" + mediaForTurn.size + " 张）；已取消单轮图片张数限制，" +
            "上下文压缩或截断前这些图像都会随请求发送。台账只表示“工具已返回过哪些帧”，不等于“当前可见或已读”；" +
            "若旧帧滑出或存在缺口，按 cursor=起始帧序号-1 重新取回后再阅读。"
        if (nextCursor < totalFrames) {
            notes += "还有 " + (totalFrames - nextCursor) + " 帧未返回；继续读取请再次调用 video_frames：id=\"" + id + "\"，" +
                "interval_seconds=" + intervalSeconds + "，start_seconds=" + startSeconds +
                "，end_seconds=" + endSeconds + "，cursor=$nextCursor。"
        }
        val subtitleState = if (mediaMeta.subtitleTracks.isEmpty()) {
            "✘（无软字幕轨）"
        } else if (mediaMeta.subtitleTracks.any { VideoProbe.isSubtitleTrackSupported(mediaMeta.container, it.codec) }) {
            "✘（尚未提取，用 attachment_extract 提取软字幕）"
        } else {
            "✘（图形或不支持格式，需 OCR/ASR 未就绪）"
        }
        notes += VideoView.contentChannels(mediaMeta, deliveredIndices.distinct().size, subtitleState, subtitleAvailable = false)
        notes += "音频转写（ASR）：依赖未就绪，当前未提供；本工具只抽取画面帧，不声称已理解音频内容。"
        notes += "以上 " + mediaForTurn.size + " 张视频帧图像已直接随本次工具结果发送给你，请结合时间戳查看画面内容。"
        WizardLogger.d(
            "VideoFrames",
            "会话 …" + sessionTag(conv) + " 附件 " + record.id + " 计划 " + planned.planTag +
                " cursor=$cursor limit=$limit 返回 " + mediaForTurn.size + " 帧，累计已返回 " + deliveredIndices.distinct().sorted(),
        )
        return ToolOutcome(
            header + "\n" + lines.joinToString("\n") + "\n" + notes.joinToString("\n"),
            false,
            mediaForTurn,
        )
    }

    private fun statusLabel(status: String): String = when (status) {
        AttachmentStatus.RECEIVING -> "接收中"
        AttachmentStatus.SAVED -> "已落盘"
        AttachmentStatus.IDENTIFIED -> "识别完成"
        AttachmentStatus.PREPROCESSING -> "预处理中"
        AttachmentStatus.UNDERSTANDABLE -> "可理解"
        AttachmentStatus.PARTIAL -> "部分可理解"
        AttachmentStatus.FAILED -> "失败"
        AttachmentStatus.CANCELLED -> "已取消"
        else -> status
    }

    /** 影子项被拒绝操作时给出的可行动指引；模型不应停留在“找不到编号” */
    private val missingActionHint =
        "可操作步骤：①回到输入栏重新选择该文件发送；②若附件卡片仍提供重试入口，先点重试；" +
            "③用 attachment_list 查看本会话已落盘附件及已生成的切片产物。"

    override suspend fun attachmentList(): ToolOutcome {
        val records = listResolved()
        val conv = currentTaskId()
        if (records.isEmpty()) return ToolOutcome("当前会话（…${sessionTag(conv)}）收件箱还没有附件。")
        val lines = records.map { item ->
            val record = item.record
            val tags = if (record.tags.isEmpty()) "" else "（标签：${record.tags.joinToString("/")}）"
            val product = if (record.products.isEmpty()) "" else "；产物：${record.products.keys.joinToString(", ")}"
            val missing = if (record.missing) "；历史引用·记录缺失，无法提取/读取/导入/切片" else ""
            val fileState = if (item.fileExists) "原件：存在" else "原件：缺失"
            "- [${record.id}] ${record.originalName} · ${record.mainType}${tags} · ${formatBytes(record.size)} · ${statusLabel(record.status)}${product}${missing} · 来源：${item.source} · $fileState"
        }
        val hint = if (records.any { it.record.missing }) {
            "\n影子项提示：存在记录缺失的历史引用。$missingActionHint"
        } else {
            ""
        }
        return ToolOutcome("当前会话（…${sessionTag(conv)}）附件共 ${records.size} 个：\n" + lines.joinToString("\n") + hint)
    }

    override suspend fun attachmentInspect(id: String): ToolOutcome {
        val item = resolveResolved(id)
            ?: return ToolOutcome("未找到附件编号 $id；请先用 attachment_list 查看当前会话的附件。", true)
        val record = item.record
        val conv = currentTaskId()
        val root = inbox().inboxRoot(conv)
        val slice = sliceRecord(id)
        if (record.mainType == AttachmentType.IMAGE || slice != null) {
            visionRefusal()?.let { return it }
        }
        val metaLines = record.meta.keys().asSequence().mapNotNull { key ->
            val value = record.meta.optString(key)
            if (value.isBlank()) null else "- $key: $value"
        }.toList()
        val productLines = record.products.map { (kind, path) -> "- $kind: $path" }
        val fileState = if (item.fileExists) "存在" else "缺失"

        val imageLines = mutableListOf<String>()
        if (slice != null) {
            imageLines += "切片信息：源附件 ${slice.sourceAttachmentId} · 原图 ${slice.sourceWidth}x${slice.sourceHeight} · " +
                "本块第 ${slice.index} 块" + (if (slice.totalBlocks > 0) " / 共 ${slice.totalBlocks} 块" else "") +
                (if (slice.planTag.isNotBlank()) " · 计划 ${slice.planTag}" else "")
            imageLines += "切片坐标：原图 (${slice.x}, ${slice.y}) ${slice.width}x${slice.height} → 输出 " +
                "${slice.effectiveOutputWidth}x${slice.effectiveOutputHeight} · scale " +
                ImageEncodingPolicy.formatScale(if (slice.scale > 0f) slice.scale else 1f) +
                " · 上重叠 ${slice.overlapTop}px / 下重叠 ${slice.overlapBottom}px"
            imageLines += "坐标映射：${slice.mapping().formula()}（坐标为原图像素）"
        } else if (record.mainType == AttachmentType.IMAGE && !record.missing) {
            val info = if (item.fileExists) imageEncoder.probe(record, root) else null
            val sourceWidth = info?.sourceWidth ?: record.meta.optInt("width", 0)
            val sourceHeight = info?.sourceHeight ?: record.meta.optInt("height", 0)
            if (sourceWidth > 0 && sourceHeight > 0) {
                val aspect = maxOf(sourceWidth, sourceHeight).toDouble() /
                    minOf(sourceWidth, sourceHeight).coerceAtLeast(1)
                imageLines += "图像尺寸：${sourceWidth}x${sourceHeight}（长宽比 " +
                    String.format(Locale.US, "%.1f", aspect) + ":1）"
                val preview = ImageEncodingPolicy.initialPreviewPlan(sourceWidth, sourceHeight)
                if (preview != null) {
                    if (preview.partial) {
                        imageLines += "初始预览：长图首屏 ${preview.output.width}x${preview.output.height}，覆盖原图 " +
                            "(${preview.sourceRect.x}, ${preview.sourceRect.y}) ${preview.sourceRect.width}x${preview.sourceRect.height}；" +
                            "这是部分预览而不是完整原图，其余部分用 image_slice 分页续取。"
                    } else {
                        imageLines += "初始预览：整图概览 ${preview.output.width}x${preview.output.height}（完整原图，长边 " +
                            "${ImageEncodingPolicy.OVERVIEW_LONG_EDGE}）。"
                    }
                }
                val needsSlice = preview?.partial == true ||
                    sourceWidth > ImageEncodingPolicy.MAX_LONG_EDGE ||
                    sourceHeight > ImageEncodingPolicy.MAX_LONG_EDGE
                if (needsSlice) {
                    val overlap = SlicePlan.DEFAULT_OVERLAP
                    val blockHeight = SlicePlan.recommendedBlockHeight(sourceWidth, sourceHeight, overlap)
                    val blocks = SlicePlan.tileRects(sourceWidth, sourceHeight, blockHeight, overlap).size
                    imageLines += "推荐切片：block_height=$blockHeight，overlap=$overlap，总块数=$blocks；" +
                        "首轮 cursor=0（默认返回全部剩余块，不设张数上限；也可用 limit 分段），后续把返回的 next_cursor 原样传入。" +
                        "每次返回会附切片台账（累计已返回/尚未返回区间）；若上下文压缩或截断导致图像滑出，按台账缺口重取。"
                } else {
                    imageLines += "读图建议：图片较短，初始概览可直接阅读；需要局部细节时用 image_slice 的 region 按原图像素坐标裁剪。"
                }
                if (sourceWidth < ImageEncodingPolicy.MIN_READABLE_WIDTH) {
                    imageLines += "可读性提示：源图宽仅 ${sourceWidth}px，低于可读宽度阈值 ${ImageEncodingPolicy.MIN_READABLE_WIDTH}px，文字可能不可读。"
                }
            } else {
                imageLines += "图像尺寸：无法读取原图边界（原件缺失或解码失败）。"
            }
        }

        val mediaLines = mutableListOf<String>()
        if ((record.mainType == AttachmentType.VIDEO || record.mainType == AttachmentType.AUDIO) &&
            !record.missing && item.fileExists
        ) {
            val mediaSource = File(root, record.relativePath)
            val mediaMeta = probeMedia(mediaSource)
            if (record.mainType == AttachmentType.VIDEO) {
                mediaLines += VideoView.metadataLines(mediaMeta, "视频元数据")
                if (mediaMeta.parsed) {
                    val extraction = if (mediaMeta.subtitleTracks.isNotEmpty()) {
                        runCatching { VideoProbe.extractSubtitles(mediaSource, mediaMeta) }.getOrNull()
                    } else {
                        null
                    }
                    val persisted = File(root, record.id + "-subtitle.txt").isFile
                    mediaLines += subtitleStatusLine(mediaMeta, extraction, persisted)
                    val frameStore = VideoFrameStore(root)
                    mediaLines += frameLedgerLines(frameStore, record.id)
                    mediaLines += VideoView.contentChannels(
                        meta = mediaMeta,
                        framesDelivered = deliveredFrameCount(frameStore, record.id),
                        subtitleState = subtitleChannelState(mediaMeta, extraction),
                        subtitleAvailable = subtitleAvailable(extraction),
                    )
                    mediaLines += "抽帧提示：用 video_frames(id=\"" + record.id + "\") 按默认 30 秒间隔均匀抽帧" +
                        "（可用 interval_seconds/start_seconds/end_seconds/cursor/limit 调整）；帧图像直接随请求发送（不限制张数）；" +
                        "音频转写（ASR）依赖未就绪，不会生成转写文本。"
                } else {
                    mediaLines += "视频元数据未解析成功（" + mediaMeta.errorCode.ifBlank { "ERR_CORRUPT" } + "）：" +
                        mediaMeta.error.ifBlank { "未读取到时长或分辨率" }
                    mediaLines += VideoView.contentChannels(mediaMeta, 0, "✘（元数据未解析，无法定位字幕轨）", false)
                }
            } else {
                mediaLines += audioMetadataLines(mediaMeta)
            }
        } else if ((record.mainType == AttachmentType.VIDEO || record.mainType == AttachmentType.AUDIO) &&
            (record.missing || !item.fileExists)
        ) {
            mediaLines += if (record.mainType == AttachmentType.VIDEO) {
                "视频元数据：原件缺失，未解析；内容可读性：0%（未提供画面帧、音频转写或字幕文本）。"
            } else {
                "音频元数据：原件缺失，未解析；音频转写（ASR）：依赖未就绪，当前未提供。"
            }
        }

        if (record.mainType == AttachmentType.IMAGE || slice != null) {
            val ledgerSourceId = slice?.sourceAttachmentId ?: record.id
            val planSlices = SliceStore(root).bySource(ledgerSourceId)
            val plans = planSlices
                .filter { it.totalBlocks > 0 && it.planTag != "roi" }
                .groupBy { it.planTag to it.totalBlocks }
            plans.forEach { (key, items) ->
                val (tag, total) = key
                val coverage = SliceLedger.coverage(total, items.map { it.index })
                imageLines += "切片台账（计划 ${tag.ifBlank { "旧记录" }}）：共 $total 块 · 已返回 ${coverage.deliveredRanges}" +
                    "（${coverage.delivered.size}/$total）· 尚未返回 ${coverage.missingRanges}" +
                    (if (!coverage.complete) "（缺口把 cursor 设为起始块序号-1 重取）" else "")
            }
            if (planSlices.isNotEmpty()) {
                imageLines += "上下文说明：已取消单轮图片张数限制，所有已返回切片都会随请求发送；若上下文压缩或截断导致图像滑出，" +
                    "台账只表示工具返回过哪些块，不代表当前可见或已读。请以本次请求实际附带的切片图像清单为准，" +
                    "缺口或已滑出的块按 cursor 重新取回后再阅读。"
            }
        }

        val completenessLines = mutableListOf<String>()
        if (record.mainType == AttachmentType.TEXT && record.meta.has("lineCount")) {
            val lineCount = record.meta.optInt("lineCount", 0)
            val totalLines = record.meta.optInt("totalLines", 0)
            val truncated = record.meta.optBoolean("truncated", false)
            completenessLines += "文本完整性：" + AttachmentCompleteness.text(lineCount, totalLines, truncated)
        }
        val docFormatName = DocumentBodyExtractor.documentFormat(record.originalName)
        val supportedDoc = docFormatName in setOf("docx", "xlsx", "pptx", "odt", "ods", "odp", "pdf")
        if (record.mainType == AttachmentType.DOCUMENT || record.products.containsKey("doc_copy") ||
            (record.mainType == AttachmentType.ARCHIVE && DocumentBodyExtractor.isKnownDocument(record.originalName))
        ) {
            val copyRel = record.products["doc_copy"]
            val copyLines = record.meta.optInt("docLines", 0).takeIf { it > 0 } ?: copyRel?.let { rel ->
                val copyFile = File(root, rel)
                if (copyFile.isFile) runCatching { copyFile.readText().lineSequence().toList().size }.getOrDefault(0) else 0
            } ?: 0
            if (copyRel != null && copyLines > 0) {
                completenessLines += "文档正文完整性：" +
                    AttachmentCompleteness.document(
                        copyLines,
                        record.meta.optInt("docTotalLines", 0),
                        record.meta.optBoolean("truncated", false),
                    )
            }
        }
        if (supportedDoc) {
            completenessLines += "文档类型：office." + docFormatName +
                "（正文用 document_extract(id=" + record.id + ") 直接读取，支持 offset/limit 分页；也可用 attachment_extract 生成正文副本）"
        }
        if (record.meta.has("structureNote")) {
            completenessLines += "文档结构：" + record.meta.optString("structureNote")
        }

        val archiveLines = mutableListOf<String>()
        if (record.mainType == AttachmentType.ARCHIVE && !supportedDoc && item.fileExists) {
            val manifest = AttachmentExtractor.archiveManifest(record, root)
            if (manifest != null) {
                if (manifest.errorCode.isNotBlank()) {
                    archiveLines += "压缩包清单：" + manifest.error.replace("\n", " ")
                } else {
                    val textLines = manifest.entries.filter { it.kind == "text" }.sumOf { it.lines }
                    archiveLines += "压缩包清单：共 " + manifest.totalCount + " 个条目（文本 " + manifest.textCount +
                        "（合计 " + textLines + " 行）· 二进制 " + manifest.binaryCount + " · 目录 " + manifest.dirCount +
                        (if (manifest.otherCount > 0) " · 未判定 " + manifest.otherCount else "") +
                        "）；解压总大小约 " + formatBytes(manifest.totalUncompressed)
                    archiveLines += "压缩包完整性：" + AttachmentCompleteness.archive(
                        manifest.entries.size, manifest.totalCount, manifest.textCount, manifest.binaryCount,
                        manifest.dirCount, manifest.otherCount,
                    )
                    if (manifest.officeFormat.isNotBlank()) {
                        archiveLines += "提示：检测到这是 Office 包（office." + manifest.officeFormat +
                            "），用 document_extract(id=" + record.id + ") 按文档读取。"
                    }
                    val preview = manifest.entries.take(60)
                    archiveLines += "逐文件清单（前 " + preview.size + " 个）："
                    preview.forEach { archiveLines += "  " + ArchiveExtractor.entryLine(it) }
                    if (manifest.entries.size > preview.size) {
                        archiveLines += "  …其余 " + (manifest.entries.size - preview.size) + " 个条目用 document_extract(id=" +
                            record.id + ", offset=" + (preview.size + 1) + ") 分页查看；单文件用 document_extract(id=" +
                            record.id + ", file=\"相对路径\") 读取。"
                    } else {
                        archiveLines += "单文件用 document_extract(id=" + record.id +
                            ", file=\"相对路径\", offset=1, limit=200) 分页读取；二进制条目传 file= 只返回元信息。"
                    }
                }
            }
        }

        val lines = listOf(
            "编号：${record.id}",
            "原始名：${record.originalName}",
            "存储名：${record.storageName.ifBlank { "无（记录缺失）" }}",
            "MIME：${record.mime}",
            "主类型：${record.mainType}",
            "标签：${record.tags.joinToString("/").ifBlank { "无" }}",
            "大小：${formatBytes(record.size)}",
            "SHA-256：${record.sha256.ifBlank { "未计算" }}",
            "状态：${statusLabel(record.status)}",
            "关联消息：${record.messageId.ifBlank { "无" }}",
            "来源：${item.source}",
            "原件：$fileState",
            "会话：…${sessionTag(conv)}",
        ) + metaLines + productLines + imageLines + mediaLines + completenessLines + archiveLines + listOf(
            "说明：" + AttachmentExtractor.capabilityNote(record),
        )
        val full = when {
            record.missing -> lines + listOf(
                "记录状态：历史引用，但收件箱记录缺失。${record.missingReason}",
                "可提取：否。$missingActionHint",
            )
            record.error.isNotBlank() -> lines + "错误：${record.error}"
            else -> lines
        }
        return ToolOutcome(full.joinToString("\n"))
    }

    override suspend fun attachmentExtract(id: String): ToolOutcome {
        val conv = currentTaskId()
        val box = inbox()
        val record = resolveRecord(id)
            ?: return ToolOutcome("未找到附件编号 $id；请先用 attachment_list 查看当前会话的附件。", true)
        if (record.missing) {
            return ToolOutcome("该附件是历史引用，收件箱记录缺失，无法提取：${record.missingReason}。$missingActionHint", true)
        }
        if (record.status == AttachmentStatus.FAILED) {
            return ToolOutcome("附件已处于失败状态：${record.error.ifBlank { "原因未记录" }}。", true)
        }
        // 图片附件的提取产物只有 OCR 文字兜底；当前模型不支持看图时直接拒绝，不执行 OCR
        if (record.mainType == AttachmentType.IMAGE) {
            visionRefusal()?.let { return it }
        }
        val root = box.inboxRoot(conv)
        val workDir = linux.workDir(currentWorkspaceId())
        val products = record.products.toMutableMap()
        val meta = JSONObject(record.meta.toString())
        val completenessLines = mutableListOf<String>()

        val source = File(root, record.relativePath)
        if (record.mainType == AttachmentType.TEXT && source.isFile) {
            val normalized = TextNormalizer.normalize(source.readBytes(), record.originalName)
            if (normalized.text.isNotEmpty()) {
                val sidecar = File(root, record.id + "-text.txt")
                sidecar.writeText(normalized.text)
                products["text_copy"] = sidecar.relativeTo(root).path
                runCatching {
                    val chatDir = ConversationFiles.ensure(workDir, conv)
                    val chatFile = File(chatDir, ConversationFiles.textCopyName(record.originalName))
                    chatFile.writeText(normalized.text)
                    val chatGuest = ConversationFiles.containerDir(conv) + "/" + chatFile.name
                    products["chat_copy"] = chatGuest
                    meta.put("chatCopy", chatGuest)
                }
                meta.put("language", normalized.language)
                meta.put("charset", normalized.charset)
                meta.put("lineCount", normalized.lineCount)
                meta.put("totalLines", normalized.totalLines)
                meta.put("truncated", normalized.truncated)
                completenessLines += AttachmentCompleteness.text(
                    normalized.lineCount,
                    normalized.totalLines,
                    normalized.truncated,
                )
                normalized.table?.let { table ->
                    meta.put("tableColumns", table.columnCount)
                    meta.put("tableRows", table.rowCount)
                    meta.put("tableOddRows", table.oddRows)
                }
            }
            val notesArray = meta.optJSONArray("notes") ?: JSONArray()
            normalized.notes.forEach { notesArray.put(it) }
            meta.put("notes", notesArray)
        }
        val imageMeta = AttachmentExtractor.imageMeta(record, root)
        imageMeta.keys().asSequence().forEach { key ->
            meta.put(key, imageMeta.optInt(key))
        }
        var archiveBlock: String? = null
        var archiveError = ""
        val archiveManifest = AttachmentExtractor.archiveManifest(record, root)
        if (archiveManifest != null) {
            if (archiveManifest.errorCode.isNotBlank()) {
                archiveError = archiveManifest.error
                meta.put("documentNote", archiveManifest.error)
            } else {
                val sidecar = File(root, record.id + "-listing.txt")
                sidecar.parentFile?.mkdirs()
                sidecar.writeText(ArchiveExtractor.renderFullManifest(archiveManifest, record.originalName, record.size))
                products["archive_listing"] = sidecar.relativeTo(root).path
                meta.put("entry_count", archiveManifest.totalCount)
                meta.put("archiveTextCount", archiveManifest.textCount)
                meta.put("archiveBinaryCount", archiveManifest.binaryCount)
                meta.put("archiveDirCount", archiveManifest.dirCount)
                if (archiveManifest.officeFormat.isNotBlank()) meta.put("officeFormat", archiveManifest.officeFormat)
                archiveBlock = ArchiveExtractor.renderManifestPage(archiveManifest, record.originalName, record.size)
            }
        }

        var docStatus: String? = null
        var docError = ""
        var docBodyBlock: String? = null
        AttachmentExtractor.documentCopy(record, root, archiveManifest?.officeFormat.orEmpty()).let { (result, copy) ->
            if (copy != null) {
                products["doc_copy"] = copy
                meta.put("docFormat", result.format)
                meta.put("structureCount", result.structureCount)
                meta.put("truncated", result.truncated)
                meta.put("docTotalLines", result.totalLines)
                if (result.structureNote.isNotBlank()) meta.put("structureNote", result.structureNote)
                if (result.format == "xlsx") {
                    meta.put("formulaCells", result.formulaCells)
                    meta.put("formulaCached", result.formulaCached)
                    meta.put("formulaUncached", result.formulaUncached)
                }
                val copyFile = File(root, copy)
                val copyLines = if (copyFile.isFile) {
                    runCatching { copyFile.readText().lineSequence().toList().size }.getOrDefault(0)
                } else {
                    0
                }
                meta.put("docLines", copyLines)
                completenessLines += AttachmentCompleteness.document(copyLines, result.totalLines, result.truncated)
                var chatGuest: String? = null
                if (copyFile.isFile) {
                    runCatching {
                        val chatDir = ConversationFiles.ensure(workDir, conv)
                        val chatFile = File(chatDir, ConversationFiles.documentCopyName(record.originalName))
                        copyFile.copyTo(chatFile, overwrite = true)
                        val guest = ConversationFiles.containerDir(conv) + "/" + chatFile.name
                        chatGuest = guest
                        products["chat_copy"] = guest
                        meta.put("chatCopy", guest)
                    }
                }
                val fullText = result.text
                if (!fullText.isNullOrEmpty()) {
                    val page = DocumentExtractView.page(
                        text = fullText,
                        totalLines = result.totalLines,
                        offset = 1,
                        limit = DocumentExtractView.DEFAULT_LINE_LIMIT,
                    )
                    docBodyBlock = DocumentExtractView.render(
                        page = page,
                        sourceLabel = "附件 " + record.originalName + "（id " + record.id + "）",
                        format = result.format,
                        sizeBytes = record.size,
                        detail = result.detail,
                        copyGuestPath = chatGuest,
                        truncated = result.truncated,
                        limit = DocumentExtractView.DEFAULT_LINE_LIMIT,
                        structureNote = result.structureNote,
                        profileNote = result.profileNote,
                    )
                }
            }
            if (result.error.isNotBlank() && result.format != "unknown") {
                meta.put("documentNote", result.error)
                docError = result.error
            }
            docStatus = result.status
        }

        var mediaBlock: String? = null
        if (record.mainType == AttachmentType.VIDEO) {
            val probe = if (source.isFile) probeMedia(source) else {
                VideoMetadata(errorCode = "ERR_NOT_FOUND", error = "视频原件不存在")
            }
            meta.put("videoParsed", probe.parsed)
            meta.put("videoSource", probe.source)
            if (probe.errorCode.isNotBlank()) {
                meta.put("videoError", probe.error.ifBlank { probe.errorCode })
            } else {
                meta.put("videoContainer", probe.container)
                meta.put("videoDurationMs", probe.durationMs)
                meta.put("videoWidth", probe.width)
                meta.put("videoHeight", probe.height)
                meta.put("videoFrameRate", probe.frameRate)
                meta.put("videoCodec", probe.videoCodec)
                meta.put("videoAudioTracks", probe.audioTracks.size)
                meta.put("videoSubtitleTracks", probe.subtitleTracks.size)
            }
            var extraction: SubtitleExtraction? = null
            if (probe.parsed && probe.subtitleTracks.isNotEmpty() && source.isFile) {
                extraction = runCatching { VideoProbe.extractSubtitles(source, probe) }.getOrElse { error ->
                    SubtitleExtraction(
                        tracksFound = probe.subtitleTracks.size,
                        supported = true,
                        note = "字幕提取失败：" + (error.message ?: "解析异常"),
                    )
                }
                val subtitleText = extraction.text
                if (!subtitleText.isNullOrEmpty()) {
                    val sidecar = File(root, record.id + "-subtitle.txt")
                    sidecar.parentFile?.mkdirs()
                    sidecar.writeText(subtitleText)
                    products["subtitle_text"] = sidecar.relativeTo(root).path
                    meta.put("videoSubtitleLines", extraction.lineCount)
                    meta.put("videoSubtitleCodec", extraction.trackCodec)
                }
            } else if (probe.parsed && probe.subtitleTracks.isEmpty()) {
                extraction = SubtitleExtraction(
                    tracksFound = 0,
                    supported = false,
                    note = "无软字幕轨（外挂 srt 请作为文本附件发送；音频转写依赖 ASR，当前未就绪）",
                )
            }
            if (extraction != null) meta.put("videoSubtitleNote", extraction.note)
            val frameStore = VideoFrameStore(root)
            val framesDelivered = deliveredFrameCount(frameStore, record.id)
            val blockLines = mutableListOf<String>()
            blockLines += VideoView.metadataLines(probe, "视频元数据")
            if (probe.parsed) {
                blockLines += subtitleStatusLine(probe, extraction, persisted = !extraction?.text.isNullOrBlank())
                blockLines += frameLedgerLines(frameStore, record.id)
                blockLines += VideoView.contentChannels(
                    meta = probe,
                    framesDelivered = framesDelivered,
                    subtitleState = subtitleChannelState(probe, extraction),
                    subtitleAvailable = subtitleAvailable(extraction),
                )
                blockLines += "内容说明：本条提取的是容器与轨道元数据" +
                    (if (!extraction?.text.isNullOrBlank()) "及软字幕文本" else "") +
                    "；画面内容请用 video_frames 抽帧查看；音频转写（ASR）依赖未就绪，当前不提供。"
            } else {
                blockLines += "视频元数据未解析成功（" + probe.errorCode.ifBlank { "ERR_CORRUPT" } + "）：" +
                    probe.error.ifBlank { "未读取到时长或分辨率" }
                blockLines += VideoView.contentChannels(probe, 0, "✘（元数据未解析，无法定位字幕轨）", false)
            }
            mediaBlock = blockLines.joinToString("\n")
        } else if (record.mainType == AttachmentType.AUDIO) {
            val probe = if (source.isFile) probeMedia(source) else {
                VideoMetadata(errorCode = "ERR_NOT_FOUND", error = "音频原件不存在")
            }
            meta.put("audioParsed", probe.parsed)
            meta.put("audioSource", probe.source)
            if (probe.errorCode.isNotBlank()) {
                meta.put("audioError", probe.error.ifBlank { probe.errorCode })
            } else {
                meta.put("audioContainer", probe.container)
                meta.put("audioDurationMs", probe.durationMs)
                meta.put("audioCodec", probe.audioTracks.firstOrNull()?.codec ?: probe.videoCodec)
                meta.put("audioTracks", probe.audioTracks.size)
            }
            mediaBlock = audioMetadataLines(probe).joinToString("\n")
        }

        val understood = when {
            record.mainType == AttachmentType.DOCUMENT -> docStatus == AttachmentStatus.UNDERSTANDABLE
            record.mainType == AttachmentType.ARCHIVE ->
                archiveError.isBlank() &&
                    (archiveManifest?.officeFormat.isNullOrBlank() || docStatus == AttachmentStatus.UNDERSTANDABLE)
            record.mainType == AttachmentType.VIDEO -> meta.optBoolean("videoParsed", false)
            record.mainType == AttachmentType.AUDIO -> meta.optBoolean("audioParsed", false)
            record.mainType in listOf(AttachmentType.IMAGE, AttachmentType.TEXT) -> true
            else -> false
        }
        val status = when {
            record.mainType == AttachmentType.DOCUMENT -> docStatus ?: AttachmentStatus.PARTIAL
            record.mainType == AttachmentType.VIDEO ->
                if (meta.optBoolean("videoParsed", false)) AttachmentStatus.UNDERSTANDABLE else AttachmentStatus.PARTIAL
            record.mainType == AttachmentType.AUDIO ->
                if (meta.optBoolean("audioParsed", false)) AttachmentStatus.UNDERSTANDABLE else AttachmentStatus.PARTIAL
            understood -> AttachmentStatus.UNDERSTANDABLE
            else -> AttachmentStatus.PARTIAL
        }
        val updated = record.copy(
            status = status,
            products = products,
            meta = meta,
            error = when {
                status == AttachmentStatus.FAILED -> docError
                archiveError.isNotBlank() -> archiveError
                else -> ""
            },
            updatedAt = System.currentTimeMillis(),
        )
        box.upsert(conv, updated)

        val productLines = products.map { (kind, path) -> "- $kind: $path" }
        val summary = when {
            productLines.isNotEmpty() -> "已生成产物：\n" + productLines.joinToString("\n")
            mediaBlock != null -> "本次未生成文件产物；元数据与通道状态见上方说明。"
            else -> "当前版本没有可生成的模型友好产物。"
        }
        val completeness = if (completenessLines.isEmpty()) "" else completenessLines.joinToString("\n")
        val leadingBlock = docBodyBlock ?: archiveBlock ?: mediaBlock
        val output = buildString {
            leadingBlock?.let { block ->
                append(block)
                append("\n\n")
            }
            append("附件 ${record.originalName}（${statusLabel(updated.status)}）\n")
            append(summary)
            if (archiveError.isNotBlank()) {
                append("\n")
                append(archiveError)
            }
            append("\n说明：")
            append(AttachmentExtractor.capabilityNote(updated))
            if (completeness.isNotEmpty()) {
                append("\n")
                append(completeness)
            }
        }
        return ToolOutcome(output)
    }

    override suspend fun attachmentRead(id: String, startLine: Int, endLine: Int): ToolOutcome {
        val conv = currentTaskId()
        val record = resolveRecord(id)
            ?: return ToolOutcome("未找到附件编号 $id；请先用 attachment_list 查看当前会话的附件。", true)
        if (record.missing) {
            return ToolOutcome("该附件是历史引用，收件箱记录缺失，无法读取：${record.missingReason}。$missingActionHint", true)
        }
        val source = inbox().sourceFile(conv, record)
        if (!source.isFile) return ToolOutcome("附件原件不存在，无法读取。", true)
        val normalized = TextNormalizer.normalize(source.readBytes(), record.originalName)
        if (normalized.text.isEmpty()) {
            return ToolOutcome("该附件不是可读文本：" + normalized.notes.joinToString("；"), true)
        }
        val (from, to) = TextNormalizer.clampRange(startLine, endLine, normalized.lineCount)
        val segment = TextNormalizer.readSegment(normalized.text, from, to)
        val header = buildString {
            append("编号：").append(record.id).append("\n")
            append("语言：").append(normalized.language).append(" · 编码：").append(normalized.charset).append("\n")
            append("行段：").append(from).append("–").append(to).append(" / ").append(normalized.lineCount)
            normalized.table?.let { table ->
                append("\n表格：").append(table.columnCount).append(" 列，").append(table.rowCount)
                append(" 行，异常行 ").append(table.oddRows)
            }
        }
        return ToolOutcome(header + "\n" + segment)
    }

    override suspend fun documentExtract(
        path: String,
        id: String,
        file: String,
        format: String,
        offset: Int,
        limit: Int,
    ): ToolOutcome {
        val conv = currentTaskId()
        val workDir = linux.workDir(currentWorkspaceId())
        val formatHint = format.trim().ifEmpty { "auto" }
        val entryPath = file.trim()
        val lineLimit = limit.coerceIn(1, DocumentExtractView.MAX_LINE_LIMIT)
        if (id.isNotEmpty()) {
            val record = resolveRecord(id)
                ?: return ToolOutcome(
                    "错误码：ERR_NOT_FOUND\n检测到：当前会话收件箱中没有附件编号 " + id + "。\n" +
                        "建议：先用 attachment_list 查看当前会话的附件编号，再用返回的 id 重试。",
                    true,
                )
            if (record.missing) {
                return ToolOutcome(
                    "错误码：ERR_NOT_FOUND\n检测到：附件 " + id + " 是历史引用，收件箱记录缺失（" + record.missingReason + "）。\n" +
                        "建议：" + missingActionHint + "，或重新发送该文件。",
                    true,
                )
            }
            val source = inbox().sourceFile(conv, record)
            if (!source.isFile) {
                return ToolOutcome(
                    "错误码：ERR_NOT_FOUND\n检测到：附件 " + record.originalName + "（id " + id + "）的原件不在收件箱缓存中。\n" +
                        "建议：重新发送该附件后再提取。",
                    true,
                )
            }
            val docFormat = DocumentBodyExtractor.documentFormat(record.originalName)
            val isDocumentExt = docFormat in setOf("docx", "xlsx", "pptx", "odt", "ods", "odp", "pdf", "legacy")
            val isText = record.mainType == AttachmentType.TEXT && !isDocumentExt
            if (!isText && !isDocumentExt) {
                if (record.mainType == AttachmentType.ARCHIVE || archiveCandidate(source, record.originalName)) {
                    return archiveResponse(
                        source = source,
                        originalName = record.originalName,
                        sourceLabel = "附件 " + record.originalName + "（id " + record.id + "）",
                        file = entryPath,
                        formatHint = formatHint,
                        offset = offset,
                        limit = lineLimit,
                        conv = conv,
                        workDir = workDir,
                    )
                }
                return ToolOutcome(
                    "错误码：ERR_UNSUPPORTED\n检测到：附件 " + record.originalName + " 的类型是 " + record.mainType + "，不是文档、文本或压缩包。\n" +
                        "建议：图片用 image_slice，文本用 attachment_read，压缩包用 document_extract 查看清单。",
                    true,
                )
            }
            if (entryPath.isNotEmpty()) {
                return ToolOutcome(
                    "错误码：ERR_UNSUPPORTED\n检测到：file 参数只适用于压缩包，当前附件是 " + docFormat + "。\n" +
                        "建议：去掉 file 参数，直接用 offset/limit 分页读取。",
                    true,
                )
            }
            return extractDocumentResponse(
                source = source,
                originalName = record.originalName,
                sourceLabel = "附件 " + record.originalName + "（id " + record.id + "）",
                formatHint = formatHint,
                offset = offset,
                limit = lineLimit,
                conv = conv,
                workDir = workDir,
                textInput = isText,
            )
        }

        val guest = ContainerFiles.resolveWorkPath(path)
            ?: return ToolOutcome(
                "错误码：ERR_INVALID_PATH\n检测到：路径 " + path + " 不合法，或位于当前工作区之外。\n" +
                    "建议：传相对 /root 的路径或 /root/... 绝对路径（例如 /root/蓝图副本.docx）；可先用 list_dir 或 find_files 查找。",
                true,
            )
        if (guest == ContainerFiles.HOME) {
            return ToolOutcome(
                "错误码：ERR_INVALID_PATH\n检测到：path 指向工作区根目录 /root。\n建议：请指定具体文档文件路径。",
                true,
            )
        }
        val relative = guest.removePrefix("/root").trimStart('/')
        val base = workDir.canonicalFile
        val local = runCatching { File(base, relative).canonicalFile }.getOrNull()
            ?: return ToolOutcome("错误码：ERR_INVALID_PATH\n检测到：路径 " + path + " 无法解析。\n建议：确认路径写法（相对 /root 或 /root/...）。", true)
        val basePath = base.toPath()
        if (local.toPath() != basePath && !local.toPath().startsWith(basePath)) {
            return ToolOutcome(
                "错误码：ERR_INVALID_PATH\n检测到：路径 " + path + " 解析后超出当前工作区（可能是符号链接指向工作区外）。\n" +
                    "建议：改用工作区内文件的真实路径。",
                true,
            )
        }
        if (!local.isFile) {
            return ToolOutcome(
                "错误码：ERR_NOT_FOUND\n检测到：工作区内不存在文件 " + path + "（或不是普通文件）。\n" +
                    "建议：确认路径相对 /root，可先用 list_dir 或 find_files 查找；已导入的附件也可能在本对话目录 /root/.wizard/chats/ 下。",
                true,
            )
        }
        if (archiveCandidate(local, local.name)) {
            return archiveResponse(
                source = local,
                originalName = local.name,
                sourceLabel = guest,
                file = entryPath,
                formatHint = formatHint,
                offset = offset,
                limit = lineLimit,
                conv = conv,
                workDir = workDir,
            )
        }
        if (entryPath.isNotEmpty()) {
            return ToolOutcome(
                "错误码：ERR_UNSUPPORTED\n检测到：file 参数只适用于压缩包，当前文件不是压缩包。\n" +
                    "建议：去掉 file 参数，直接用 offset/limit 分页读取。",
                true,
            )
        }
        return extractDocumentResponse(
            source = local,
            originalName = local.name,
            sourceLabel = guest,
            formatHint = formatHint,
            offset = offset,
            limit = lineLimit,
            conv = conv,
            workDir = workDir,
            textInput = false,
        )
    }

    /** 判断文件是否应按压缩包处理：已接入的文档格式不进入此路径，避免 OOXML 退回条目清单 */
    private fun archiveCandidate(source: File, originalName: String): Boolean {
        if (DocumentBodyExtractor.documentFormat(originalName) in setOf("docx", "xlsx", "pptx", "odt", "ods", "odp", "pdf", "legacy")) {
            return false
        }
        val header = ByteArray(8)
        val read = runCatching { source.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read >= 2 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()) return true
        val ext = originalName.substringAfterLast('.', "").lowercase()
        return ext in setOf("zip", "apk", "jar", "war", "aab", "apks", "xapk", "epub", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar")
    }

    /** 压缩包统一入口：file 非空按单文件分页取件；否则清单先行；改名 Office 包自动转交文档解析 */
    private fun archiveResponse(
        source: File,
        originalName: String,
        sourceLabel: String,
        file: String,
        formatHint: String,
        offset: Int,
        limit: Int,
        conv: String,
        workDir: File,
    ): ToolOutcome {
        if (file.isNotEmpty()) {
            return extractArchiveEntry(source, sourceLabel, file, offset, limit, conv, workDir)
        }
        val manifest = ArchiveExtractor.inspect(source)
        if (manifest.errorCode.isNotBlank()) return ToolOutcome(manifest.error, true)
        if (manifest.officeFormat.isNotBlank()) {
            if (formatHint == "auto" || formatHint == manifest.officeFormat) {
                return extractDocumentResponse(
                    source = source,
                    originalName = originalName,
                    sourceLabel = sourceLabel,
                    formatHint = manifest.officeFormat,
                    offset = offset,
                    limit = limit,
                    conv = conv,
                    workDir = workDir,
                    textInput = false,
                )
            }
            return ToolOutcome(
                "错误码：ERR_TYPE_MISMATCH\n检测到：压缩包内实际是 Office 包（office." + manifest.officeFormat +
                    "），但 format 指定为 " + formatHint + "。\n" +
                    "建议：改用 format=" + manifest.officeFormat + " 或去掉 format 重试；查看条目清单请去掉 format 并传 file 参数。",
                true,
            )
        }
        if (formatHint != "auto") {
            return ToolOutcome(
                "错误码：ERR_TYPE_MISMATCH\n检测到：这是普通压缩包（共 " + manifest.totalCount +
                    " 个条目），不是 " + formatHint + " 文档。\n" +
                    "建议：去掉 format 查看压缩包清单；单文件用 document_extract(file=\"相对路径\", offset=1, limit=200) 读取。",
                true,
            )
        }
        return ToolOutcome(ArchiveExtractor.renderManifestPage(manifest, originalName, source.length(), offset, limit))
    }

    /** 读取压缩包内单个条目：文本按行分页并写正文副本，二进制只返回元信息 */
    private fun extractArchiveEntry(
        source: File,
        sourceLabel: String,
        file: String,
        offset: Int,
        limit: Int,
        conv: String,
        workDir: File,
    ): ToolOutcome {
        val entry = ArchiveExtractor.readEntry(source, file)
        if (entry.errorCode.isNotBlank()) return ToolOutcome(entry.error, true)
        if (entry.kind == "binary") return ToolOutcome(ArchiveExtractor.renderBinaryInfo(entry))
        val text = entry.text.orEmpty()
        val label = sourceLabel + " :: " + entry.path
        if (text.isEmpty()) {
            val emptyPage = DocumentExtractView.Page(
                body = "",
                startLine = offset.coerceAtLeast(1),
                endLine = 0,
                totalLines = 0,
                copyLines = 0,
                stoppedByChars = false,
                partialLine = false,
                nextOffset = null,
            )
            val rendered = DocumentExtractView.render(
                page = emptyPage,
                sourceLabel = label,
                format = "zip 条目",
                sizeBytes = entry.size,
                detail = "条目 " + entry.path + " · 编码 " + entry.charset,
                copyGuestPath = null,
                truncated = entry.truncated,
                limit = limit,
                emptyNote = entry.notes.joinToString("；").ifBlank { "（该条目为空文件）" },
                structureNote = "压缩包内条目：" + entry.path,
            )
            return ToolOutcome(rendered)
        }
        val chatCopyGuest = runCatching {
            val chatDir = ConversationFiles.ensure(workDir, conv)
            val prefix = source.name.substringBeforeLast('.', source.name).ifBlank { "archive" }
            val copyName = ConversationFiles.safeFileName(prefix + "-" + entry.path)
            val chatFile = File(chatDir, copyName)
            chatFile.writeText(text)
            ConversationFiles.containerDir(conv) + "/" + chatFile.name
        }.getOrNull()
        val page = DocumentExtractView.page(text = text, totalLines = entry.totalLines, offset = offset, limit = limit)
        val start = offset.coerceAtLeast(1)
        if (page.copyLines > 0 && start > page.copyLines) {
            return ToolOutcome("offset=" + start + " 超出条目正文行数（共 " + page.copyLines + " 行），请把 offset 调到 1-" + page.copyLines + "。")
        }
        val detailParts = mutableListOf("条目 " + entry.path, "编码 " + entry.charset)
        entry.notes.filter { it.isNotBlank() }.forEach { detailParts += it }
        val rendered = DocumentExtractView.render(
            page = page,
            sourceLabel = label,
            format = "zip 条目",
            sizeBytes = entry.size,
            detail = detailParts.joinToString(" · "),
            copyGuestPath = chatCopyGuest,
            truncated = entry.truncated,
            limit = limit,
            structureNote = "压缩包内条目：" + entry.path,
        )
        return ToolOutcome(rendered)
    }

    /** document_extract 的统一执行与输出：文档走同一解析管线，文本走归一化，正文副本写入本对话目录 */
    private fun extractDocumentResponse(
        source: File,
        originalName: String,
        sourceLabel: String,
        formatHint: String,
        offset: Int,
        limit: Int,
        conv: String,
        workDir: File,
        textInput: Boolean,
    ): ToolOutcome {
        val result: DocumentExtractResult = if (textInput) {
            val normalized = TextNormalizer.normalize(source.readBytes(), originalName)
            if (normalized.text.isEmpty()) {
                val note = normalized.notes.joinToString("；").ifBlank { "文件为空或不是可读文本" }
                return ToolOutcome(
                    "错误码：ERR_NO_TEXT_PART\n检测到：附件 " + originalName + " 归一化后没有可读文本（" + note + "）。\n" +
                        "建议：该附件可能不是文本文件，请用 attachment_read 或 attachment_inspect 查看说明。",
                    true,
                )
            }
            DocumentExtractResult(
                format = "text",
                text = normalized.text,
                structureCount = normalized.lineCount,
                status = AttachmentStatus.UNDERSTANDABLE,
                error = "",
                truncated = normalized.truncated,
                totalLines = normalized.totalLines,
                errorCode = "",
                detail = "文本归一化",
                structureNote = "已按文本归一化，共 " + normalized.totalLines + " 行",
            )
        } else {
            DocumentBodyExtractor.extract(source, originalName, formatHint)
        }
        if (result.status == AttachmentStatus.FAILED || (result.text == null && result.errorCode.isNotEmpty())) {
            val message = result.error.ifBlank { "错误码：" + result.errorCode + "\n文档提取失败。" }
            return ToolOutcome(message, true)
        }
        if (result.text == null) {
            val emptyPage = DocumentExtractView.Page(
                body = "",
                startLine = offset.coerceAtLeast(1),
                endLine = 0,
                totalLines = 0,
                copyLines = 0,
                stoppedByChars = false,
                partialLine = false,
                nextOffset = null,
            )
            val rendered = DocumentExtractView.render(
                page = emptyPage,
                sourceLabel = sourceLabel,
                format = result.format,
                sizeBytes = source.length(),
                detail = result.detail,
                copyGuestPath = null,
                truncated = false,
                limit = limit,
                emptyNote = result.error.ifBlank { "（未发现文本部件）" },
                structureNote = result.structureNote,
                profileNote = result.profileNote,
            )
            return ToolOutcome(rendered)
        }
        val chatCopyGuest = runCatching {
            val chatDir = ConversationFiles.ensure(workDir, conv)
            val fileName = if (result.format == "text") {
                ConversationFiles.textCopyName(originalName)
            } else {
                ConversationFiles.documentCopyName(originalName)
            }
            val chatFile = File(chatDir, fileName)
            chatFile.writeText(result.text)
            ConversationFiles.containerDir(conv) + "/" + chatFile.name
        }.getOrNull()
        val page = DocumentExtractView.page(
            text = result.text,
            totalLines = result.totalLines,
            offset = offset,
            limit = limit,
        )
        val start = offset.coerceAtLeast(1)
        if (page.copyLines > 0 && start > page.copyLines) {
            return ToolOutcome("offset=" + start + " 超出正文行数（共 " + page.copyLines + " 行），请把 offset 调到 1-" + page.copyLines + "。")
        }
        val rendered = DocumentExtractView.render(
            page = page,
            sourceLabel = sourceLabel,
            format = result.format,
            sizeBytes = source.length(),
            detail = result.detail,
            copyGuestPath = chatCopyGuest,
            truncated = result.truncated,
            limit = limit,
            structureNote = result.structureNote,
            profileNote = result.profileNote,
        )
        return ToolOutcome(rendered)
    }

    override suspend fun attachmentImport(id: String, targetPath: String): ToolOutcome {
        val conv = currentTaskId()
        val box = inbox()
        val record = resolveRecord(id)
            ?: return ToolOutcome("未找到附件编号 $id；请先用 attachment_list 查看当前会话的附件。", true)
        if (record.missing) {
            return ToolOutcome("该附件是历史引用，收件箱记录缺失，无法导入：${record.missingReason}。$missingActionHint", true)
        }
        val source = box.sourceFile(conv, record)
        if (!source.isFile) return ToolOutcome("附件原件已不存在，无法导入：${record.originalName}", true)

        val workDir = linux.workDir(currentWorkspaceId())
        val explicitTarget = targetPath.trim()
        val defaulted = explicitTarget.isEmpty()
        val guest = if (defaulted) {
            ConversationFiles.ensure(workDir, conv)
            ConversationFiles.defaultImportGuestPath(conv, record.originalName)
        } else {
            ContainerFiles.resolveWorkPath(explicitTarget)
                ?: return ToolOutcome("目标路径不合法：只能导入到容器工作目录 /root 下。", true)
        }
        if (guest == ContainerFiles.HOME) return ToolOutcome("导入目标不能是工作区根目录本身，请指定具体文件路径。", true)

        val relative = guest.removePrefix("/root").trimStart('/')
        val localTarget = runCatching { File(workDir, relative).canonicalFile }.getOrNull()
            ?: return ToolOutcome("目标路径不合法：$relative", true)
        val rootPath = workDir.canonicalFile.toPath()
        if (localTarget.toPath() != rootPath && !localTarget.toPath().startsWith(rootPath)) {
            return ToolOutcome("目标路径超出当前工作区范围：$relative", true)
        }

        val overwrite = localTarget.exists()
        localTarget.parentFile?.mkdirs()
        runCatching { source.copyTo(localTarget, overwrite = true) }
            .onFailure { return ToolOutcome("导入文件失败：" + (it.message ?: "写入出错"), true) }

        val updated = record.copy(
            products = record.products + ("workspace_import" to guest),
            status = AttachmentStatus.UNDERSTANDABLE,
            updatedAt = System.currentTimeMillis(),
        )
        box.upsert(conv, updated)
        val action = if (overwrite) "覆盖" else "导入"
        val targetLabel = if (defaulted) "本对话文件目录" else "工作区"
        val hint = if (defaulted) "该文件只跟随本对话，不进入项目根目录；用户未指定去留时可在收尾汇总询问。" else ""
        return ToolOutcome("已${action}到${targetLabel}：" + displayWorkPath(guest) + "（" + formatBytes(source.length()) + "）。${hint}普通提取产物保留在附件缓存，未写入长期记忆。")
    }

    /**
     * 接收外部分享或系统选择器给出的文件 Uri，落盘到指定会话收件箱。
     *
     * 会话标识由调用方显式传入：缺少会话标识时直接拒绝，不再按无上下文回落 default 目录，
     * 避免附件落到别的会话收件箱导致本轮请求查不到图片记录。
     */
    suspend fun ingestAttachment(
        uri: Uri,
        originalName: String,
        messageId: String,
        workspaceId: String,
        conversationId: String,
    ): AttachmentRecord? {
        if (conversationId.isBlank()) {
            WizardLogger.w("AgentToolHost", "附件接收缺少会话标识，已拒绝落盘：$originalName")
            return null
        }
        val workspace = workspaceId.ifBlank { currentWorkspaceId() }
        val mime = runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val stream = runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull()
        if (stream == null) {
            // 空流或读取异常不能静默丢记录：落一条 FAILED 记录，便于界面展示失败原因与重试入口
            val now = System.currentTimeMillis()
            val record = AttachmentRecord(
                id = UUID.randomUUID().toString(),
                originalName = AttachmentFiles.sanitizeDisplayName(originalName),
                storageName = "",
                relativePath = "",
                mime = mime.ifBlank { "application/octet-stream" },
                mainType = AttachmentType.UNKNOWN,
                size = 0L,
                status = AttachmentStatus.FAILED,
                workspaceId = workspace,
                conversationId = conversationId,
                messageId = messageId,
                createdAt = now,
                updatedAt = now,
                error = "无法打开文件内容（ContentResolver 返回空流或读取异常）",
            )
            inbox().upsert(conversationId, record)
            WizardLogger.w(
                "AgentToolHost",
                "附件接收失败：会话 …${sessionTag(conversationId)}，名称 $originalName，原因：空流；FAILED 记录 ${record.id}",
            )
            return record
        }
        return inbox().ingest(conversationId, messageId, originalName, mime, stream, workspace)
    }

    override suspend fun memoryStoreBatch(drafts: List<MemoryDraft>): ToolOutcome {
        if (!linux.isReady()) {
            return ToolOutcome("本地 Linux 环境还没装好，暂时无法写入记忆。", true)
        }
        if (!linux.ensureProvisioned()) {
            return ToolOutcome(
                "内置记忆库还没准备好：" + (linux.provisionError() ?: "请到「我的 → Linux 环境」查看状态并重试。"),
                true,
            )
        }
        val workspaceId = currentWorkspaceId()
        val taskId = currentTaskId()
        val conversationId = if (taskId == "default") "" else taskId
        val statements = drafts.take(20).mapNotNull { draft ->
            val text = MemoryRanking.normalizeContent(draft.content)
            if (text.isEmpty() || text.length > 4000) return@mapNotNull null
            val kind = MemoryRanking.normalizeKind(draft.kind, text)
            val importance = draft.importance.coerceIn(0.1, 1.0)
            var scope = MemoryScope.parseOrNull(draft.scope) ?: MemoryScope.WORKSPACE
            if (scope == MemoryScope.CONVERSATION && conversationId.isEmpty()) scope = MemoryScope.WORKSPACE
            if (scope == MemoryScope.GLOBAL) {
                MemorySql.queuePromotion(text, kind, importance, conversationId, draft.promotedFrom)
            } else {
                val scopeKey = if (scope == MemoryScope.CONVERSATION) conversationId else workspaceId
                MemorySql.store(
                    text = text,
                    kind = kind,
                    importance = importance,
                    workspaceId = workspaceId,
                    scope = scope,
                    scopeKey = scopeKey,
                    parentWorkspaceId = MemoryTierPolicy.parentWorkspaceId(scope, workspaceId),
                    promotedFrom = draft.promotedFrom,
                )
            }
        }
        if (statements.isEmpty()) return ToolOutcome("没有需要写入的有效记忆。", true)
        val batchSql = statements.joinToString("\n")
        val result = memoryDb.query(batchSql, tupleOnly = true, timeoutMs = 90_000L)
        if (result.exitCode != 0) {
            val detail = result.output.trim().ifEmpty { "退出码 " + result.exitCode }
            return ToolOutcome("写入记忆失败：" + detail.take(1200), true)
        }
        val rows = result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val inserted = rows.count { it.substringAfterLast('\t') == "inserted" }
        val merged = rows.count { it.substringAfterLast('\t') == "merged" }
        val queued = rows.count { it.substringAfterLast('\t') == "queued" }
        val queuedDuplicates = rows.count { it.substringAfterLast('\t') == "pending_duplicate" }
        return ToolOutcome(
            "自动记忆写入完成：新增 $inserted 条，合并强化 $merged 条，提交全局待审批 $queued 条" +
                if (queuedDuplicates > 0) "（跳过重复待审批 $queuedDuplicates 条）。" else "。",
        )
    }

    /** 当前协程绑定的工作区；没有绑定时归入默认工作区 */
    private suspend fun currentWorkspaceId(): String =
        currentCoroutineContext()[WorkspaceContext]?.workspaceId?.takeIf { it.isNotBlank() }
            ?: WorkspaceDefaults.DEFAULT_ID

    /** 当前协程绑定的任务标识（当前对话）；后台任务没有绑定时归入 default */
    private suspend fun currentTaskId(): String =
        currentCoroutineContext()[WorkspaceContext]?.taskId?.takeIf { it.isNotBlank() } ?: "default"

    /** 在容器内真实探测模型声称已启动/可访问的本地服务，供最终答复真实性守卫使用 */
    suspend fun verifyLocalServiceClaim(claim: LocalServiceClaimGuard.ServiceClaim): LocalServiceClaimGuard.ProbeResult {
        val script = LocalServiceClaimGuard.buildProbeScript(claim)
        val result = runCatching { linux.run(script, 20_000L) }.getOrElse { error ->
            return LocalServiceClaimGuard.ProbeResult(
                ok = false,
                detail = "容器自动探测执行异常：" + (error.message ?: error.javaClass.simpleName),
                rawOutput = "",
            )
        }
        return LocalServiceClaimGuard.parseProbeOutput(claim, result.output, result.exitCode)
    }

    /** 删除某个工作区在记忆库里的全部条目：工作区级 + 其下对话级，不影响全局与其他工作区 */
    suspend fun purgeWorkspaceMemories(workspaceId: String) {
        if (workspaceId.isBlank() || workspaceId == WorkspaceDefaults.DEFAULT_ID) return
        if (!linux.isReady() || !linux.isProvisioned()) return
        val result = memoryDb.query(MemorySql.purgeWorkspace(workspaceId), tupleOnly = true, timeoutMs = 60_000L)
        if (result.exitCode != 0) {
            WizardLogger.w("AgentToolHost", "清理工作区记忆失败：${result.output.take(300)}")
        }
    }

    /** 删除单个对话的对话级记忆，工作区级与全局级保持不变 */
    suspend fun purgeConversationMemories(conversationId: String, workspaceId: String) {
        if (conversationId.isBlank() || workspaceId.isBlank()) return
        if (!linux.isReady() || !linux.isProvisioned()) return
        val result = memoryDb.query(
            MemorySql.purgeConversation(conversationId, workspaceId),
            tupleOnly = true,
            timeoutMs = 60_000L,
        )
        if (result.exitCode != 0) {
            WizardLogger.w("AgentToolHost", "清理对话级记忆失败：${result.output.take(300)}")
        }
    }

    /** 读取当前对话的对话级记忆，供对话结束/删除前提炼提升 */
    suspend fun conversationMemoriesForRefinement(conversationId: String, workspaceId: String): List<MemoryRecord> {
        if (conversationId.isBlank() || workspaceId.isBlank()) return emptyList()
        if (!linux.isReady() || !linux.isProvisioned()) return emptyList()
        val result = memoryDb.query(
            MemorySql.conversationMemories(conversationId, workspaceId),
            tupleOnly = true,
            timeoutMs = 60_000L,
        )
        if (result.exitCode != 0) {
            WizardLogger.w("AgentToolHost", "读取对话级记忆失败：${result.output.take(300)}")
            return emptyList()
        }
        return result.output.lines().mapNotNull { line ->
            val parts = line.trim().split('\t', limit = 4)
            if (parts.size < 4) return@mapNotNull null
            val recordId = parts[0].toLongOrNull() ?: return@mapNotNull null
            MemoryRecord(
                id = recordId,
                content = parts[3],
                vectorScore = 0.0,
                kind = parts[1].ifBlank { "fact" },
                importance = parts[2].toDoubleOrNull() ?: 0.5,
                scope = MemoryScope.CONVERSATION.wire,
                scopeKey = conversationId,
                parentWorkspaceId = workspaceId,
            )
        }
    }

    override suspend fun webSearch(
        query: String,
        engine: String,
        limit: Int,
        site: String,
        fetchTop: Int,
        timeRange: String,
        objective: String,
        queries: List<String>,
        allowedSites: List<String>,
        excludeSites: List<String>,
        publishedAfter: String,
        publishedBefore: String,
        depth: String,
        maxChars: Int,
        githubType: String,
    ): ToolOutcome = webSearchHost.webSearch(
        query = query,
        engine = engine,
        limit = limit,
        site = site,
        fetchTop = fetchTop,
        timeRange = timeRange,
        objective = objective,
        queries = queries,
        allowedSites = allowedSites,
        excludeSites = excludeSites,
        publishedAfter = publishedAfter,
        publishedBefore = publishedBefore,
        depth = depth,
        maxChars = maxChars,
        githubType = githubType,
    )

    // ———————————————— 网页账号会话（登录中心 / 工具守卫共用） ————————————————

    /**
     * 把站点 Cookie 以私有 0600 文件写入当前工作区（对应容器 /root/.cache/wizard-web/<site>.cookies），
     * 返回容器内路径供 ContainerHttp 的 cookieJarPath 使用；Cookie 内容绝不经过命令行参数或日志。
     */
    private suspend fun prepareWebCookieJar(siteId: String): String? {
        val site = WebAccountSites.byId(siteId) ?: return null
        val jarText = webAccounts.cookieJarText(site.id) ?: return null
        val root = linux.workDir(currentWorkspaceId())
        return WebAccountFiles.writeCookieJar(root, site.id, jarText)
    }

    /**
     * 登录中心在 WebView 完成登录后调用：校验提取到的 Cookie 包含 HttpOnly 会话 Cookie，
     * 再用同一 Cookie 文件请求站点身份页验证账号并解析登录名；成功后加密保存并置为已登录。
     */
    suspend fun completeWebLogin(siteId: String, cookieHeader: String): WebLoginOutcome {
        val site = WebAccountSites.byId(siteId)
            ?: return WebLoginOutcome.Failure(WebLoginReason.NotLoggedIn, "不支持的站点：" + siteId)
        val cookies = WebCookieJar.parseCookieHeader(cookieHeader, site)
        if (!WebCookieJar.hasSessionCookie(cookies, site)) {
            return WebLoginOutcome.Failure(
                WebLoginReason.SessionCookieMissing,
                "未读取到 " + site.displayName + " 的 HttpOnly 会话 Cookie，登录尚未完成或当前系统不允许读取会话 Cookie，请重试登录。",
            )
        }
        val jarText = WebCookieJar.toNetscape(cookies)
        val containerPath = withContext(Dispatchers.IO) {
            WebAccountFiles.writeCookieJar(linux.workDir(currentWorkspaceId()), site.id, jarText)
        } ?: return WebLoginOutcome.Failure(WebLoginReason.NotLoggedIn, "无法写入私有 Cookie 文件，请确认本地环境可用后重试。")
        val login = try {
            verifySiteLogin(site, containerPath)
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            return WebLoginOutcome.Failure(
                WebLoginReason.NotLoggedIn,
                "验证 " + site.displayName + " 登录状态失败：" + (error.message?.take(240) ?: "网络异常") + "，请稍后重试。",
            )
        }
        if (login.isBlank()) {
            return WebLoginOutcome.Failure(
                WebLoginReason.NotLoggedIn,
                site.displayName + " 未确认登录状态，请确认已完成登录并看到已登录的站点页面后再试。",
            )
        }
        val identity = WebAccountIdentity(siteId = site.id, login = login, displayName = login, verifiedAt = System.currentTimeMillis())
        webAccounts.saveLogin(site.id, cookies, identity)
        WizardLogger.i("WebAccount", "站点 " + site.id + " 登录验证通过：@" + login)
        return WebLoginOutcome.Success(identity)
    }

    /** 使用已保存的 Cookie 重新验证站点登录态；失败时标记会话失效 */
    suspend fun verifyWebAccount(siteId: String): WebLoginOutcome {
        val site = WebAccountSites.byId(siteId)
            ?: return WebLoginOutcome.Failure(WebLoginReason.NotLoggedIn, "不支持的站点：" + siteId)
        val cookies = webAccounts.cookiesOf(site.id)
        if (cookies.isEmpty() || !WebCookieJar.hasSessionCookie(cookies, site)) {
            webAccounts.markExpired(site.id, "缺少会话 Cookie")
            return WebLoginOutcome.Failure(WebLoginReason.SessionCookieMissing, "未找到 " + site.displayName + " 的登录会话，请重新登录。")
        }
        val containerPath = withContext(Dispatchers.IO) {
            WebAccountFiles.writeCookieJar(linux.workDir(currentWorkspaceId()), site.id, WebCookieJar.toNetscape(cookies))
        } ?: return WebLoginOutcome.Failure(WebLoginReason.NotLoggedIn, "无法写入私有 Cookie 文件。")
        val login = try {
            verifySiteLogin(site, containerPath)
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            return WebLoginOutcome.Failure(WebLoginReason.NotLoggedIn, "验证 " + site.displayName + " 登录状态失败：" + (error.message?.take(240) ?: "网络异常"))
        }
        if (login.isBlank()) {
            webAccounts.markExpired(site.id, "登录会话已失效")
            return WebLoginOutcome.Failure(WebLoginReason.SessionExpired, site.displayName + " 登录会话已失效，请重新登录。")
        }
        val identity = WebAccountIdentity(siteId = site.id, login = login, displayName = login, verifiedAt = System.currentTimeMillis())
        webAccounts.saveLogin(site.id, cookies, identity)
        return WebLoginOutcome.Success(identity)
    }

    /** 退出登录：清除加密存储与私有 Cookie 文件，并清理 WebView 内该站点 Cookie */
    suspend fun logoutWebAccount(siteId: String) {
        val site = WebAccountSites.byId(siteId) ?: return
        val cookies = webAccounts.clearLogin(site.id)
        withContext(Dispatchers.IO) {
            WebAccountFiles.deleteCookieJar(linux.workDir(currentWorkspaceId()), site.id)
        }
        withContext(Dispatchers.Main.immediate) {
            WebAccountCookieBridge.clearSiteCookies(site, cookies)
        }
        WizardLogger.i("WebAccount", "站点 " + site.id + " 已退出登录并清除 Cookie")
    }

    /** 用 Cookie 文件抓取站点身份页并解析登录名（GitHub 为 meta name="user-login"） */
    private suspend fun verifySiteLogin(site: WebAccountSite, containerPath: String): String {
        val html = fetchPublicTextRetry(
            url = site.identityProbeUrl,
            headers = mapOf(
                "User-Agent" to site.userAgent,
                "Accept" to "text/html,application/xhtml+xml",
                "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
            ),
            method = "GET",
            body = null,
            attempts = 1,
            cookieJarPath = containerPath,
        )
        return when (site.id) {
            WebAccountSites.GITHUB_ID -> GithubSearchParser.parseGithubLoginFromHtml(html)
            else -> ""
        }
    }

    override suspend fun webFetch(
        url: String,
        query: String,
        offset: Int,
        maxChars: Int,
    ): ToolOutcome {
        val cleaned = url.trim()
        if (cleaned.isEmpty()) return ToolOutcome("url 不能为空", true)
        val uri = parseHttpUri(cleaned) ?: return ToolOutcome("地址不合法：" + url, true)
        if (!isAllowedHttpUri(uri)) return ToolOutcome("不允许访问本机或内网地址：" + (uri.host ?: url), true)
        val limit = maxChars.coerceIn(500, 12_000)
        val start = offset.coerceAtLeast(0)

        val kind = FileKindDetector.kindOf(cleaned, null)
        if (kind != FileKind.HTML) {
            return ToolOutcome(
                "目标是${kindLabel(kind)}，不是可直接解析的网页；请先用 download_file 保存到工作区，" +
                    "再走 attachment_extract / read_file 等既有文档提取链路读取，不要在 fetch 内重写解析。",
                true,
            )
        }

        val html = try {
            fetchPublicTextRetry(cleaned, mapOf("User-Agent" to mobileUserAgent, "Accept" to "text/html,application/xhtml+xml"))
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            val status = Regex("HTTP\\s+(\\d+)").find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val classified = FetchErrorClassifier.classify(status, error.message)
            return ToolOutcome("网页抓取失败：" + FetchErrorClassifier.describe(classified) +
                "（" + (error.message ?: "未知原因") + "）", true)
        }
        if (html.indexOf('\u0000') >= 0) {
            return ToolOutcome("目标地址返回的内容不是可读文本网页，无法提取正文。", true)
        }
        val page = WebPageParser.parse(html, cleaned)
        val readable = page.text
        if (readable.isBlank()) {
            if (FetchErrorClassifier.looksLikeJsRender(html, readable)) {
                return ToolOutcome(FetchErrorClassifier.describe(FetchError.JS_RENDER), true)
            }
            return ToolOutcome("网页没有提取到可读正文（可能需要登录、由脚本动态渲染或禁止抓取）。", true)
        }
        val focus = query.replace(Regex("\\s+"), " ").trim()
        if (focus.isNotEmpty()) {
            val passages = (limit / 600).coerceIn(3, 8)
            val excerpt = WebPageExtractor.extract(html, focus, maxPassages = passages, maxChars = limit)
            if (excerpt.isNotBlank()) {
                return ToolOutcome(
                    buildPageHeader(cleaned, page, readable.length) +
                        "\n相关片段（按问题提取，最多 " + passages + " 段）：\n\n" + excerpt +
                        "\n\n提示：需要读全文时去掉 query，再按 offset 分页读取。",
                )
            }
        }
        if (start >= readable.length) {
            return ToolOutcome("offset=$start 已超出正文长度（共 ${readable.length} 字符）。")
        }
        val end = (start + limit).coerceAtMost(readable.length)
        val chunk = readable.substring(start, end)
        val remaining = readable.length - end
        val header = buildString {
            append(buildPageHeader(cleaned, page, readable.length))
            append("\n正文位置：").append(start).append("-").append(end).append(" / ").append(readable.length).append(" 字符")
            if (remaining > 0) append("（还有 ").append(remaining).append(" 字符，继续读取请传 offset=").append(end).append("）")
        }
        return ToolOutcome(header + "\n\n" + chunk)
    }

    private fun buildPageHeader(url: String, page: FetchedPage, totalChars: Int): String = buildString {
        append("网页：").append(url)
        if (page.title.isNotBlank()) append("\n标题：").append(page.title)
        if (page.author.isNotBlank()) append("\n作者：").append(page.author)
        if (page.published.isNotBlank()) {
            append("\n发布时间：").append(WebSearchOptimizer.formatPublished(page.published))
        }
        if (page.site.isNotBlank()) append("\n站点：").append(page.site)
        if (page.canonicalUrl.isNotBlank()) append("\n规范地址：").append(page.canonicalUrl)
        if (page.headings.isNotEmpty()) {
            append("\n章节：")
            val outline = page.headings.take(8).joinToString(" / ") { heading ->
                "#".repeat(heading.level.coerceIn(1, 6)) + " " + heading.text.replace(Regex("\\s+"), " ").take(48)
            }
            append(outline)
            if (page.headings.size > 8) append(" …（共 ").append(page.headings.size).append(" 段）")
        }
        if (page.links.isNotEmpty()) append("\n正文链接：").append(page.links.size).append(" 条")
        append("\n正文共 ").append(totalChars).append(" 字符")
    }

    private fun kindLabel(kind: FileKind): String = when (kind) {
        FileKind.PDF -> "PDF 文档"
        FileKind.OFFICE -> "Office 文档"
        FileKind.CSV -> "CSV 表格"
        FileKind.MARKDOWN -> "Markdown 文件"
        FileKind.CODE -> "代码文件"
        FileKind.ARCHIVE -> "压缩包"
        FileKind.IMAGE -> "图片"
        FileKind.HTML -> "网页"
        FileKind.OTHER -> "其他类型文件"
    }

    override suspend fun jobTool(
        action: String,
        command: String,
        id: String,
        offset: Long,
        lines: Int,
    ): ToolOutcome = jobToolWithEngine(action, command, id, offset, lines, "auto")

    override suspend fun jobToolWithEngine(
        action: String,
        command: String,
        id: String,
        offset: Long,
        lines: Int,
        engine: String,
    ): ToolOutcome {
        val cleanAction = action.trim().lowercase(Locale.ROOT)
        if (cleanAction != "start") return jobToolInProot(action, command, id, offset, lines)
        val preference = RuntimeToolRouting.parseEngine(engine)
        val routeVm = runtime != null && (
            preference == EnginePreference.QEMU_VM ||
                (preference == EnginePreference.AUTO && RuntimeToolRouting.jobRequiresVm(command))
            )
        return if (routeVm) {
            withEngineFooter(startBackgroundJobInVm(command), RuntimeEngine.QEMU_VM)
        } else {
            withEngineFooter(jobToolInProot(action, command, id, offset, lines), RuntimeEngine.PROOT_RS)
        }
    }

    private suspend fun jobToolInProot(
        action: String,
        command: String,
        id: String,
        offset: Long,
        lines: Int,
    ): ToolOutcome {
        return when (action.trim().lowercase(Locale.ROOT)) {
            "start" -> startBackgroundJob(command)
            "status" -> jobStatus(id)
            "logs" -> jobLogs(id, offset, lines)
            "stop" -> stopBackgroundJob(id)
            "list" -> listBackgroundJobs()
            else -> ToolOutcome("action 只能是 start、status、logs、stop、list。", true)
        }
    }

    private suspend fun startBackgroundJob(command: String, fakeRoot: Boolean = true): ToolOutcome {
        val cmd = command.trim()
        if (cmd.isEmpty()) return ToolOutcome("action=start 需要提供 command。", true)
        val active = jobs.values.count { it.status == BackgroundJob.STATUS_RUNNING }
        if (active >= MAX_ACTIVE_JOBS) {
            return ToolOutcome("后台任务已有 $active 个在运行，最多同时运行 $MAX_ACTIVE_JOBS 个；请先停止不需要的任务。", true)
        }
        val id = "job-" + jobCounter.incrementAndGet()
        val scriptPath = JOB_DIR + "/" + id + ".sh"
        val logPath = JOB_DIR + "/" + id + ".log"
        val script = buildString {
            appendLine("#!/bin/sh")
            appendLine("set -o pipefail 2>/dev/null")
            appendLine("{")
            // 后台 job 内的 apk 安装同样用容器 flock 加锁，避免与前台 apk_tool / shell 抢包数据库锁
            appendLine(if (ApkPackageNames.containsApkMutation(cmd)) ApkPackageNames.wrapWithFlock(cmd) else cmd)
            appendLine("} 2>&1 | tee -a " + ContainerFiles.quote(logPath))
        }
        // 与容器 /root 同路径的宿主 .wizard/jobs 目录：直接写脚本，不再进 proot 跑 base64 分块写入
        val writeError = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(File(linux.workDir(currentWorkspaceId()), ".wizard"), "jobs")
                if (!dir.isDirectory && !dir.mkdirs()) return@runCatching "无法创建任务目录 " + dir.absolutePath
                val scriptFile = File(dir, id + ".sh")
                scriptFile.writeText(script, Charsets.UTF_8)
                null
            }.getOrElse { error -> error.message ?: "未知 IO 错误" }
        }
        if (writeError != null) {
            return ToolOutcome(
                "启动后台任务失败：无法写入任务脚本（宿主侧写入 .wizard/jobs/$id.sh 失败）：" + writeError.take(400),
                true,
            )
        }
        // keepAlive：后台常驻任务存在期间让 :linux 服务提升为前台服务并持有唤醒锁，切后台不被冻结
        val session = linux.openCommand("/bin/sh " + scriptPath, capture = false, fakeRoot = fakeRoot, keepAlive = true)
            ?: return ToolOutcome(
                "后台任务无法启动：隔离进程当前不可用，命令未执行（不会退回应用主进程运行）。",
                true,
            )
        val job = BackgroundJob(
            id = id,
            command = cmd,
            logPath = logPath,
            engine = RuntimeEngine.PROOT_RS,
            startedAt = System.currentTimeMillis(),
            closeSession = { session.close() },
        )
        jobs[id] = job
        pruneJobHistory()
        collectJobOutput(job, session.events)
        // 等一小会儿收集启动输出：若任务在启动窗口内就失败退出，直接作为失败结果返回，
        // 不再笼统显示「后台任务已启动」误导模型以为服务已经在运行。
        var waited = 0L
        while (waited < 700L && job.status == BackgroundJob.STATUS_RUNNING) {
            delay(100L)
            waited += 100L
        }
        val startText = formatJobStart(job)
        if (job.status == BackgroundJob.STATUS_FAILED) {
            return ToolOutcome(
                startText + "\n失败：后台任务启动后立即退出（" + (job.error ?: ("退出码 " + (job.exitCode ?: -1))) + "），服务并未保持运行。",
                true,
            )
        }
        if (job.status == BackgroundJob.STATUS_RUNNING) {
            return ToolOutcome(
                startText + "\n提示：job start 只表示进程已拉起，不代表端口已经可访问；若要向用户声称服务已启动/可访问，必须再用 shell 实际请求对应端口或接口验证成功。",
            )
        }
        return ToolOutcome(startText)
    }

    /** 在 QEMU 虚拟机里启动后台任务，输出流由宿主持续收集到内存缓冲 */
    private suspend fun startBackgroundJobInVm(command: String): ToolOutcome {
        val cmd = command.trim()
        if (cmd.isEmpty()) return ToolOutcome("action=start 需要提供 command。", true)
        val active = jobs.values.count { it.status == BackgroundJob.STATUS_RUNNING }
        if (active >= MAX_ACTIVE_JOBS) {
            return ToolOutcome("后台任务已有 $active 个在运行，最多同时运行 $MAX_ACTIVE_JOBS 个；请先停止不需要的任务。", true)
        }
        val host = runtime ?: return ToolOutcome("后台任务无法启动：虚拟机运行时未接入当前工具宿主。", true)
        val id = "job-" + jobCounter.incrementAndGet()
        val logPath = JOB_DIR + "/" + id + ".log"
        val wrapped = "mkdir -p " + ContainerFiles.quote(JOB_DIR) + "; set -o pipefail 2>/dev/null; {\n" +
            cmd + "\n} 2>&1 | tee -a " + ContainerFiles.quote(logPath)
        currentCoroutineContext()[ToolProgressReporter]?.onProgress?.invoke(
            ToolProgressUpdate(percent = 10, text = "正在准备虚拟机并创建后台任务…"),
        )
        val ready = host.manager.ensureReady(RuntimeEngine.QEMU_VM)
            .getOrElse { error ->
                return ToolOutcome(
                    "后台任务无法启动：虚拟机未就绪（" + (error.message ?: error.javaClass.simpleName) + "）。\n提示：先在「Linux 环境」页确认虚拟机状态。",
                    true,
                )
            }
        val session = ready.exec(
            ExecRequest(
                command = listOf("/bin/bash", "-lc", wrapped),
                workspaceId = currentWorkspaceId(),
                timeoutMs = null,
                engine = EnginePreference.QEMU_VM,
            ),
        ).getOrElse { error ->
            return ToolOutcome(
                "后台任务无法启动：虚拟机内创建任务失败（" + (error.message ?: error.javaClass.simpleName) + "）。",
                true,
            )
        }
        val job = BackgroundJob(
            id = id,
            command = cmd,
            logPath = logPath,
            engine = RuntimeEngine.QEMU_VM,
            startedAt = System.currentTimeMillis(),
            closeSession = { jobScope.launch { runCatching { session.cancel() } } },
        )
        jobs[id] = job
        pruneJobHistory()
        collectJobOutput(job, vmJobEvents(session))
        var waited = 0L
        while (waited < 700L && job.status == BackgroundJob.STATUS_RUNNING) {
            delay(100L)
            waited += 100L
        }
        val startText = formatJobStart(job)
        if (job.status == BackgroundJob.STATUS_FAILED) {
            return ToolOutcome(
                startText + "\n失败：后台任务启动后立即退出（" + (job.error ?: ("退出码 " + (job.exitCode ?: -1))) + "），服务并未保持运行。",
                true,
            )
        }
        if (job.status == BackgroundJob.STATUS_RUNNING) {
            return ToolOutcome(
                startText + "\n提示：虚拟机模式任务运行在持久 system.ext4 中；端口默认仅虚拟机内部可访问，如需宿主机访问请通过端口转发规则或后续预览功能。",
            )
        }
        return ToolOutcome(startText)
    }

    private fun vmJobEvents(session: ExecSession): Flow<LinuxEvent> = flow {
        session.events.collect { event ->
            when (event) {
                is ExecEvent.Started -> Unit
                is ExecEvent.Stdout -> emit(LinuxEvent.Output(event.bytes))
                is ExecEvent.Stderr -> emit(LinuxEvent.Output(event.bytes))
                is ExecEvent.Exited -> emit(LinuxEvent.Exit(event.exitCode))
                is ExecEvent.Error -> emit(LinuxEvent.Failure(event.message))
                is ExecEvent.OutputGap -> emit(
                    LinuxEvent.Output("\n[输出过大，虚拟机已丢弃最早 ${event.lostBytes} 字节]\n".toByteArray()),
                )
            }
        }
    }

    private fun collectJobOutput(job: BackgroundJob, events: Flow<LinuxEvent>) {
        jobScope.launch {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
            val chars = CharBuffer.allocate(16 * 1024)
            try {
                events.collect { event ->
                    when (event) {
                        is LinuxEvent.Output -> {
                            val bytes = ByteBuffer.wrap(event.bytes)
                            while (true) {
                                chars.clear()
                                val result = decoder.decode(bytes, chars, false)
                                chars.flip()
                                if (chars.hasRemaining()) {
                                    job.append(chars.toString())
                                }
                                if (!result.isOverflow) break
                            }
                        }

                        is LinuxEvent.Exit -> job.markExited(event.code)
                        is LinuxEvent.Failure -> job.markFailed(event.message)
                    }
                }
                if (job.status == BackgroundJob.STATUS_RUNNING) {
                    job.markFailed("任务输出流意外结束")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                job.markFailed(error.message ?: "读取任务输出失败")
            }
        }
    }

    private fun pruneJobHistory() {
        if (jobs.size <= MAX_RETAINED_JOBS) return
        val removable = jobs.values
            .filter { it.status != BackgroundJob.STATUS_RUNNING }
            .sortedBy { it.startedAt }
        var excess = jobs.size - MAX_RETAINED_JOBS
        for (job in removable) {
            if (excess <= 0) break
            jobs.remove(job.id, job)
            excess--
        }
    }

    private fun findJob(id: String): BackgroundJob? {
        val key = id.trim()
        if (key.isEmpty()) return null
        return jobs[key]
    }

    private fun formatJobStart(job: BackgroundJob): String {
        val builder = StringBuilder()
        builder.append("后台任务已启动\n")
        builder.append("任务：").append(job.id).append('\n')
        builder.append("状态：").append(job.statusLabel()).append('\n')
        job.exitCode?.let { builder.append("退出码：").append(it).append('\n') }
        job.error?.let { builder.append("错误：").append(it.take(400)).append('\n') }
        builder.append("命令：").append(job.command.replace('\n', ' ').take(300)).append('\n')
        builder.append("引擎：").append(job.engine.id).append("（").append(job.engine.label).append("）\n")
        builder.append("工作目录：/root\n")
        builder.append("日志：").append(job.logPath).append('\n')
        builder.append("查看状态：job(action=status, id=").append(job.id).append(")；")
        builder.append("读取输出：job(action=logs, id=").append(job.id).append(")")
        val tail = job.logBuffer.tail(20, 1200)
        if (tail.isBlank()) {
            if (job.status == BackgroundJob.STATUS_RUNNING) {
                builder.append("\n\n任务正在后台运行，暂时没有输出。")
            }
        } else {
            builder.append("\n\n启动输出：\n").append(tail)
        }
        return builder.toString()
    }

    private fun jobStatus(id: String): ToolOutcome {
        val raw = id.trim()
        if (raw.isEmpty()) return ToolOutcome("action=status 需要提供任务编号 id。", true)
        val job = findJob(raw)
            ?: return ToolOutcome("没有找到后台任务：$raw（用 action=list 查看现有任务）。", true)
        val now = System.currentTimeMillis()
        val elapsedSeconds = ((job.finishedAt ?: now) - job.startedAt).coerceAtLeast(0L) / 1000L
        val builder = StringBuilder()
        builder.append("任务：").append(job.id).append('\n')
        builder.append("状态：").append(job.statusLabel()).append('\n')
        builder.append("退出码：").append(job.exitCode?.toString() ?: "尚未结束").append('\n')
        job.error?.let { builder.append("错误：").append(it.take(400)).append('\n') }
        builder.append("命令：").append(job.command.replace('\n', ' ').take(300)).append('\n')
        builder.append("引擎：").append(job.engine.id).append("（").append(job.engine.label).append("）\n")
        builder.append("耗时：").append(elapsedSeconds).append(" 秒\n")
        builder.append("日志：").append(job.logPath).append('\n')
        builder.append("输出：累计 ").append(job.logBuffer.total).append(" 字符，内存保留从偏移 ")
            .append(job.logBuffer.bufferedFrom).append(" 开始\n")
        val tail = job.logBuffer.tail(40, 2200)
        builder.append("最近输出：\n")
        if (tail.isBlank()) builder.append("（暂时没有输出）") else builder.append(tail)
        return ToolOutcome(builder.toString())
    }

    private fun jobLogs(id: String, offset: Long, lines: Int): ToolOutcome {
        val raw = id.trim()
        if (raw.isEmpty()) return ToolOutcome("action=logs 需要提供任务编号 id。", true)
        val job = findJob(raw)
            ?: return ToolOutcome("没有找到后台任务：$raw（用 action=list 查看现有任务）。", true)
        val maxChars = 6_000
        val builder = StringBuilder()
        builder.append("任务：").append(job.id)
        builder.append("  状态：").append(job.statusLabel())
        builder.append("  引擎：").append(job.engine.id)
        job.exitCode?.let { builder.append("  退出码：").append(it) }
        builder.append('\n').append("日志：").append(job.logPath).append('\n')
        if (offset >= 0L) {
            val slice = job.logBuffer.readSince(offset, maxChars)
            if (slice.truncated) {
                builder.append("注意：偏移 ").append(offset).append(" 之前的输出已被内存缓冲淘汰，最早保留偏移为 ")
                    .append(slice.retainedFrom).append("；完整日志见上方文件路径。\n")
            }
            if (slice.text.isEmpty()) {
                builder.append("从 offset=").append(slice.nextOffset).append(" 开始没有新的输出。")
                if (job.status == BackgroundJob.STATUS_RUNNING) builder.append("任务仍在运行，稍后再查。")
            } else {
                builder.append(slice.text)
                builder.append("\n\nnext_offset=").append(slice.nextOffset)
                if (slice.remainingChars > 0L) {
                    builder.append("；还有 ").append(slice.remainingChars)
                        .append(" 字符未读，继续用 offset=").append(slice.nextOffset).append(" 读取")
                } else if (job.status == BackgroundJob.STATUS_RUNNING) {
                    builder.append("；任务仍在运行，稍后用 offset=").append(slice.nextOffset).append(" 读取新增输出")
                } else {
                    builder.append("；任务已结束，没有更多输出")
                }
            }
            return ToolOutcome(builder.toString())
        }
        val safeLines = lines.coerceIn(1, 500)
        val tail = job.logBuffer.tail(safeLines, maxChars)
        if (job.logBuffer.bufferedFrom > 0L) {
            builder.append("注意：更早的输出已从内存缓冲淘汰（保留从偏移 ")
                .append(job.logBuffer.bufferedFrom).append(" 开始），完整日志见上方文件路径。\n")
        }
        val next = job.logBuffer.total
        builder.append("最近输出（next_offset=").append(next).append("）：\n")
        if (tail.isBlank()) builder.append("（暂时没有输出）") else builder.append(tail)
        builder.append("\n\n后续增量读取用 offset=").append(next)
        return ToolOutcome(builder.toString())
    }

    private fun stopBackgroundJob(id: String): ToolOutcome {
        val raw = id.trim()
        if (raw.isEmpty()) return ToolOutcome("action=stop 需要提供任务编号 id。", true)
        val job = findJob(raw)
            ?: return ToolOutcome("没有找到后台任务：$raw（用 action=list 查看现有任务）。", true)
        if (job.status != BackgroundJob.STATUS_RUNNING) {
            return ToolOutcome("任务 ${job.id} 已经结束（${job.statusLabel()}），不需要停止。\n日志：${job.logPath}")
        }
        job.markStopped()
        runCatching { job.closeSession() }
        return ToolOutcome(
            "已停止后台任务 ${job.id}（引擎：" + job.engine.id + "）。\n命令：" + job.command.replace('\n', ' ').take(200) +
                "\n日志保留在：" + job.logPath,
        )
    }

    private fun listBackgroundJobs(): ToolOutcome {
        if (jobs.isEmpty()) return ToolOutcome("当前没有后台任务。")
        val now = System.currentTimeMillis()
        val builder = StringBuilder("后台任务（").append(jobs.size).append(" 个）：\n")
        jobs.values.sortedBy { it.startedAt }.forEach { job ->
            val elapsed = ((job.finishedAt ?: now) - job.startedAt).coerceAtLeast(0L) / 1000L
            builder.append("- ").append(job.id).append(" · ").append(job.statusLabel())
            builder.append(" · ").append(job.engine.id)
            job.exitCode?.let { builder.append(" · 退出码 ").append(it) }
            builder.append(" · ").append(elapsed).append(" 秒 · ")
                .append(job.command.replace('\n', ' ').take(120)).append('\n')
        }
        builder.append("用 action=status 或 logs 查看某个任务的详情，传 id 指定任务。")
        return ToolOutcome(builder.toString())
    }

    override suspend fun checkpointTool(action: String, id: String, note: String): ToolOutcome {
        return when (action.trim().lowercase(Locale.ROOT)) {
            "create" -> {
                val (created, error) = createCheckpointSnapshot(note)
                if (created == null) {
                    ToolOutcome(error ?: "创建检查点失败", true)
                } else {
                    val active = jobs.values.count { it.status == BackgroundJob.STATUS_RUNNING }
                    val warning = if (active > 0) "\n提示：当前还有 $active 个后台任务在运行，快照可能只捕捉到中间状态。" else ""
                    ToolOutcome(
                        "已创建检查点：${created.id}\n大小：${formatByteSize(created.sizeBytes)}\n" +
                            "说明：${Checkpoints.sanitizeNote(note).ifBlank { "（无）" }}$warning\n" +
                            "需要对比差异用 diff_file，回滚用 checkpoint(action=restore, id=${created.id})。",
                    )
                }
            }

            "list" -> listCheckpoints()

            "restore" -> restoreCheckpoint(id)

            else -> ToolOutcome("action 只能是 create、list、restore；对比差异请用 diff_file。", true)
        }
    }

    private suspend fun createCheckpointSnapshot(note: String): Pair<CreatedCheckpoint?, String?> {
        val created = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        for (attempt in 1..20) {
            val id = if (attempt == 1) "cp-$stamp" else "cp-$stamp-$attempt"
            val result = linux.run(Checkpoints.createCommand(id, note, created), 180_000L)
            val output = result.output.trim()
            if (output.contains(Checkpoints.EXISTS_MARKER)) continue
            if (result.exitCode != 0) {
                val reason = output.lineSequence()
                    .filterNot { it.contains(Checkpoints.OK_MARKER) || it == Checkpoints.EXISTS_MARKER }
                    .joinToString("\n").trim()
                    .ifEmpty { "退出码 " + result.exitCode }
                return null to "创建检查点失败：$reason"
            }
            val markerLine = output.lineSequence().firstOrNull { it.startsWith(Checkpoints.OK_MARKER) }
            if (markerLine == null) {
                return null to "创建检查点失败：容器没有返回成功标记\n" + output.take(500)
            }
            val size = markerLine.removePrefix(Checkpoints.OK_MARKER).trim().split(' ').lastOrNull()?.toLongOrNull() ?: 0L
            return CreatedCheckpoint(id, size) to null
        }
        return null to "创建检查点失败：短时间内同名快照过多，请稍后再试"
    }

    private suspend fun listCheckpoints(): ToolOutcome {
        val result = linux.run(Checkpoints.listCommand(), 30_000L)
        val output = result.output.trim()
        if (result.exitCode != 0) {
            return ToolOutcome("读取检查点列表失败：" + output.ifEmpty { "退出码 " + result.exitCode }.take(600), true)
        }
        val items = Checkpoints.parseList(output)
        if (items.isEmpty()) return ToolOutcome("还没有检查点。需要回滚保护时先调用 checkpoint(action=create)。")
        val builder = StringBuilder("检查点列表（共 ").append(items.size).append(" 个，最多保留 ")
            .append(Checkpoints.MAX_KEEP).append(" 个）：\n")
        items.forEach { item ->
            builder.append("- ").append(item.id)
                .append(" · ").append(item.created.ifBlank { "时间未知" })
                .append(" · ").append(formatByteSize(item.sizeBytes))
            if (item.note.isNotBlank()) builder.append(" · ").append(item.note)
            builder.append('\n')
        }
        builder.append("对比用 checkpoint(action=diff, id=...)；恢复用 checkpoint(action=restore, id=...)。")
        return ToolOutcome(builder.toString())
    }

    private suspend fun restoreCheckpoint(id: String): ToolOutcome {
        val key = id.trim()
        if (!Checkpoints.validId(key)) return ToolOutcome("检查点编号不合法：$key", true)
        val active = jobs.values.count { it.status == BackgroundJob.STATUS_RUNNING }
        if (active > 0) {
            return ToolOutcome("还有 $active 个后台任务在运行，先停止它们再恢复检查点，避免文件被同时改写。", true)
        }
        val archive = Checkpoints.ROOT + "/" + key + "/workspace.tar.gz"
        val check = linux.run("if [ -f " + ContainerFiles.quote(archive) + " ]; then echo '__WIZARD_FOUND__'; else echo '__WIZARD_MISSING__'; fi", 10_000L)
        if (!check.output.contains("__WIZARD_FOUND__")) {
            return ToolOutcome("检查点不存在或已损坏：$key（用 action=list 查看可用检查点）。", true)
        }
        val (safety, safetyError) = createCheckpointSnapshot("恢复 $key 前自动备份")
        if (safety == null) {
            return ToolOutcome("恢复已取消：无法先备份当前工作目录。\n" + (safetyError ?: ""), true)
        }
        val result = linux.run(Checkpoints.restoreCommand(key), 180_000L)
        val output = result.output.trim()
        if (result.exitCode != 0 || !output.contains(Checkpoints.RESTORE_OK_MARKER)) {
            val reason = output.lineSequence()
                .filterNot { it == Checkpoints.RESTORE_OK_MARKER || it == Checkpoints.MISSING_MARKER || it == Checkpoints.BROKEN_MARKER }
                .joinToString("\n").trim()
                .ifEmpty { "退出码 " + result.exitCode }
            return ToolOutcome(
                "恢复检查点 $key 失败：$reason\n当前状态已提前备份到：${safety.id}（可用它再次恢复）",
                true,
            )
        }
        return ToolOutcome(
            "已把工作目录 /root 恢复到检查点 $key。\n" +
                "恢复前的状态自动备份为：${safety.id}\n" +
                "运行数据目录（.wizard、.wizard-checkpoints、.cache）保持不变。",
        )
    }

    override suspend fun todoTool(action: String, items: List<TodoItem>, explanation: String): ToolOutcome {
        return when (action.trim().lowercase(Locale.ROOT)) {
            "read" -> {
                val raw = withContext(Dispatchers.IO) {
                    val file = File(File(linux.workDir(currentWorkspaceId()), ".wizard"), "todo.json")
                    if (!file.isFile) return@withContext null
                    runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                }
                if (raw.isNullOrBlank()) {
                    return ToolOutcome("当前没有任务清单。可以用 action=write 写入清单。")
                }
                val (state, error) = TodoList.decode(raw)
                if (state == null) return ToolOutcome(error ?: "读取任务清单失败", true)
                ToolOutcome(TodoList.render(state.items, state.explanation))
            }

            "write" -> {
                val json = TodoList.encode(items, explanation, System.currentTimeMillis())
                // 容器里的 /root 就是宿主工作区目录，待办清单直接写宿主 .wizard/todo.json，
                // 不再为一次写入去 proot 里 fork base64/mkdir 子进程（繁忙时很容易 30 秒超时）
                val writeError = withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(linux.workDir(currentWorkspaceId()), ".wizard")
                        if (!dir.isDirectory && !dir.mkdirs()) return@runCatching "无法创建目录 " + dir.absolutePath
                        val file = File(dir, "todo.json")
                        val tmp = File(dir, "todo.json.tmp")
                        tmp.writeText(json, Charsets.UTF_8)
                        if (!tmp.renameTo(file)) {
                            file.writeText(json, Charsets.UTF_8)
                            tmp.delete()
                        }
                        null
                    }.getOrElse { error -> error.message ?: "未知 IO 错误" }
                }
                if (writeError != null) {
                    return ToolOutcome("写入任务清单失败（宿主侧写入 .wizard/todo.json 失败）：" + writeError.take(400), true)
                }
                if (items.isEmpty()) {
                    ToolOutcome("任务清单已清空。")
                } else {
                    ToolOutcome("任务清单已更新。\n" + TodoList.render(items, explanation))
                }
            }

            else -> ToolOutcome("action 只能是 read 或 write。", true)
        }
    }

    override suspend fun scratchTool(action: String, memory: ScratchMemory): ToolOutcome = withContext(Dispatchers.IO) {
        val workspaceId = currentWorkspaceId()
        val taskId = currentTaskId()
        val workDir = linux.workDir(workspaceId)
        val path = ScratchWorkspace.containerPath(taskId)
        try {
            when (action.trim().lowercase(Locale.ROOT)) {
                "status" -> {
                    val dir = ScratchWorkspace.ensureTask(workDir, taskId)
                    val stats = ScratchWorkspace.stats(dir)
                    val saved = ScratchWorkspace.readMemory(workDir, taskId)
                    val builder = StringBuilder()
                    builder.append("临时目录：").append(path).append("（不进入项目文件统计和检查点）\n")
                    builder.append("当前占用：").append(stats.files).append(" 个文件，")
                        .append(formatByteSize(stats.bytes)).append('\n')
                    builder.append("目录结构：scripts/ 测试脚本、screenshots/ 临时截图、logs/ 临时日志、memory.md、memory.json\n")
                    builder.append("临时记忆：\n")
                    if (saved == null) {
                        builder.append("尚未记录。多步骤任务可用 task_memory(action=write) 保存目标、已验证结论、下一步和产物。\n")
                    } else {
                        builder.append(ScratchWorkspace.formatSummary(saved)).append('\n')
                    }
                    builder.append("清理当前任务临时目录用 scratch(action=clear)，需要用户审批；清理前先把要交付的文件复制到工作区正式目录。")
                    ToolOutcome(builder.toString().take(outputLimit))
                }

                "read_memory" -> {
                    val saved = ScratchWorkspace.readMemory(workDir, taskId)
                    if (saved == null) {
                        ToolOutcome("临时记忆尚未记录。多步骤任务可用 task_memory(action=write, goal=...) 保存目标、已验证结论、下一步和产物。")
                    } else {
                        ToolOutcome(
                            "临时记忆（memory.md / memory.json）：\n" +
                                ScratchWorkspace.formatSummary(saved) +
                                "\n临时目录：" + path,
                        )
                    }
                }

                "write_memory" -> {
                    val existing = ScratchWorkspace.readMemory(workDir, taskId)
                    val now = System.currentTimeMillis()
                    val merged = ScratchWorkspace.normalizeMemory(
                        goal = memory.goal.ifBlank { existing?.goal.orEmpty() },
                        status = memory.status.ifBlank { existing?.status ?: ScratchMemory.STATUS_IN_PROGRESS },
                        notes = memory.notes.ifBlank { existing?.notes.orEmpty() },
                        facts = memory.facts.ifEmpty { existing?.facts.orEmpty() },
                        next = memory.next.ifEmpty { existing?.next.orEmpty() },
                        artifacts = memory.artifacts.ifEmpty { existing?.artifacts.orEmpty() },
                        updatedAt = now,
                    )
                    val saved = ScratchWorkspace.writeMemory(workDir, taskId, merged)
                    ToolOutcome(
                        "临时记忆已更新（memory.md / memory.json）：\n" +
                            ScratchWorkspace.formatSummary(saved) +
                            "\n临时目录：" + path,
                    )
                }

                "clear" -> {
                    val result = ScratchWorkspace.clearTask(workDir, taskId)
                    if (!result.existed) {
                        ToolOutcome("当前任务临时目录已经是空的，无需清理。")
                    } else {
                        ToolOutcome(
                            "已清理当前任务临时目录 " + path + "：删除 " + result.removedFiles +
                                " 个文件，释放 " + formatByteSize(result.freedBytes) +
                                "。目录会在后续需要时重新创建；需要交付的产物请确认已经复制到工作区正式目录。",
                        )
                    }
                }

                else -> ToolOutcome("action 只能是 status、read_memory、write_memory 或 clear。", true)
            }
        } catch (error: Throwable) {
            error.rethrowIfCancellation()
            ToolOutcome("临时目录操作失败：" + (error.message ?: "未知原因"), true)
        }
    }

    override suspend fun workspaceStatus(): ToolOutcome {
        val statCmd = "cd /root || exit 2; " +
            "files=\$(find . -type f ! -path './.wizard-checkpoints/*' ! -path './.wizard/*' ! -path './.cache/*' 2>/dev/null | wc -l | tr -d ' '); " +
            "size=\$(du -sk . 2>/dev/null | cut -f1 | tr -d ' '); " +
            "echo '__WIZARD_WS_STAT__|'\$files'|'\$size; " +
            "ls -1A . 2>/dev/null | grep -v -E '^\\.(wizard|wizard-checkpoints|cache)\$' | head -20"
        val stat = linux.run(statCmd, 30_000L)
        if (stat.exitCode != 0) {
            return ToolOutcome("读取工作区状态失败：" + stat.output.trim().ifEmpty { "退出码 " + stat.exitCode }.take(600), true)
        }
        val statLines = stat.output.lines().map { it.trimEnd('\r') }
        val markerIndex = statLines.indexOfFirst { it.startsWith("__WIZARD_WS_STAT__|") }
        if (markerIndex < 0) {
            return ToolOutcome("读取工作区状态失败：容器没有返回统计信息。", true)
        }
        val statParts = statLines[markerIndex].removePrefix("__WIZARD_WS_STAT__|").split('|')
        val files = statParts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
        val sizeKb = statParts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
        val entries = statLines.drop(markerIndex + 1).map { it.trim() }.filter { it.isNotEmpty() }.take(20)

        val builder = StringBuilder()
        builder.append("工作区 /root：").append(files).append(" 个文件，占用约 ")
            .append(formatByteSize(sizeKb * 1024L)).append("（含运行数据目录）\n")
        builder.append("顶层条目（最多 20 个）：\n")
        if (entries.isEmpty()) builder.append("（空）\n") else {
            entries.forEach { builder.append("- ").append(it).append('\n') }
        }

        val todo = todoTool("read", emptyList(), "")
        builder.append("任务清单：\n")
        if (todo.isError) {
            builder.append(todo.output.take(600)).append('\n')
        } else if (todo.output.startsWith("当前没有任务清单")) {
            builder.append("暂无任务清单（可用 todo 工具写入）\n")
        } else {
            builder.append(todo.output.take(1500)).append('\n')
        }

        val list = linux.run(Checkpoints.listCommand(), 30_000L)
        val checkpoints = if (list.exitCode == 0) Checkpoints.parseList(list.output) else emptyList()
        if (checkpoints.isEmpty()) {
            builder.append("检查点：暂无（修改文件前可用 checkpoint(action=create) 创建）\n")
        } else {
            builder.append("检查点：共 ").append(checkpoints.size).append(" 个，最近 ")
                .append(minOf(3, checkpoints.size)).append(" 个：\n")
            checkpoints.take(3).forEach { item ->
                builder.append("- ").append(item.id)
                    .append(" · ").append(item.created.ifBlank { "时间未知" })
                    .append(" · ").append(formatByteSize(item.sizeBytes))
                if (item.note.isNotBlank()) builder.append(" · ").append(item.note)
                builder.append('\n')
            }
        }

        val scratchWorkDir = linux.workDir(currentWorkspaceId())
        val scratchTaskId = currentTaskId()
        val scratchStats = ScratchWorkspace.stats(ScratchWorkspace.taskDir(scratchWorkDir, scratchTaskId))
        builder.append("当前任务临时目录：").append(ScratchWorkspace.containerPath(scratchTaskId))
            .append("（").append(scratchStats.files).append(" 个文件，")
            .append(formatByteSize(scratchStats.bytes)).append("）\n")

        val memory = memoryTool("status", "", "", -1L, 5, "", 0.0)
        builder.append("长期记忆：").append(memory.output.trim().take(400)).append('\n')
        builder.append("查看具体记忆用 memory_search(action=search, query=...)；对比差异用 diff_file，回滚用 checkpoint(action=restore)。")
        return ToolOutcome(builder.toString().take(outputLimit))
    }

    private suspend fun latestCheckpoint(): CheckpointInfo? {
        val result = linux.run(Checkpoints.listCommand(), 30_000L)
        if (result.exitCode != 0) return null
        return Checkpoints.parseList(result.output).firstOrNull()
    }

    override suspend fun diffFile(
        path: String,
        other: String,
        checkpoint: String,
        context: Int,
        offset: Int,
        maxLines: Int,
    ): ToolOutcome {
        val cleaned = path.trim()
        val otherRaw = other.trim()
        val checkpointRaw = checkpoint.trim()
        if (otherRaw.isNotEmpty() && checkpointRaw.isNotEmpty()) {
            return ToolOutcome("other 和 checkpoint 只能选一个。", true)
        }
        val wholeWorkspace = cleaned.isEmpty() || cleaned == "." || cleaned == "./" ||
            cleaned == "/" || cleaned == ContainerFiles.HOME
        if (wholeWorkspace) {
            if (otherRaw.isNotEmpty()) return ToolOutcome("对比整个工作区时不能传 other。", true)
            val key = checkpointRaw.ifEmpty {
                latestCheckpoint()?.id
                    ?: return ToolOutcome("还没有检查点，无法对比工作区差异。需要保护现场时先调用 checkpoint(action=create)。", true)
            }
            if (!Checkpoints.validId(key)) return ToolOutcome("检查点编号不合法：$key", true)
            val result = linux.run(Checkpoints.diffCommand(key), 60_000L)
            val output = result.output.trim()
            if (result.exitCode != 0 || output.contains(Checkpoints.MISSING_MARKER) || output.contains(Checkpoints.BROKEN_MARKER)) {
                val reason = output.lineSequence()
                    .filterNot { it == Checkpoints.MISSING_MARKER || it == Checkpoints.BROKEN_MARKER }
                    .joinToString("\n").trim()
                    .ifEmpty { "退出码 " + result.exitCode }
                return ToolOutcome("对比检查点失败：$reason", true)
            }
            val diffText = output.lines()
                .filterNot { it == Checkpoints.MISSING_MARKER || it == Checkpoints.BROKEN_MARKER }
                .joinToString("\n").trim()
            return if (diffText.isEmpty()) {
                ToolOutcome("当前工作目录与检查点 $key 完全一致。")
            } else {
                ToolOutcome("检查点 $key 与当前工作目录的差异（快照 → 当前）：\n" + diffText.take(outputLimit))
            }
        }
        return diffSingleFile(cleaned, otherRaw, checkpointRaw, context, offset, maxLines)
    }

    private suspend fun diffSingleFile(
        cleaned: String,
        otherRaw: String,
        checkpointRaw: String,
        context: Int,
        offset: Int,
        maxLines: Int,
    ): ToolOutcome {
        val newGuest = ContainerFiles.resolveWorkPath(cleaned)
            ?: return ToolOutcome("路径不合法：$cleaned。请传工作区内的相对路径（相对 /root）。", true)
        if (newGuest == ContainerFiles.HOME) return ToolOutcome("diff_file 只比较单个文件，不能比较整个 /root。", true)
        val ctx = context.coerceIn(0, 10)
        val start = offset.coerceAtLeast(0)
        val max = maxLines.coerceIn(20, 400)
        val relNew = newGuest.removePrefix(ContainerFiles.HOME + "/")

        val oldGuest: String?
        val checkpointId: String?
        if (otherRaw.isNotEmpty()) {
            val resolved = ContainerFiles.resolveWorkPath(otherRaw)
                ?: return ToolOutcome("other 路径不合法：$otherRaw。请传工作区内的相对路径（相对 /root）。", true)
            if (resolved == ContainerFiles.HOME) return ToolOutcome("diff_file 只比较单个文件。", true)
            oldGuest = resolved
            checkpointId = null
        } else {
            oldGuest = null
            checkpointId = checkpointRaw.ifEmpty {
                latestCheckpoint()?.id
                    ?: return ToolOutcome("还没有检查点，无法与历史版本对比。可以传 other 比较两个当前文件，或先创建检查点。", true)
            }
            if (!Checkpoints.validId(checkpointId)) return ToolOutcome("检查点编号不合法：$checkpointId", true)
        }

        val command = if (oldGuest != null) {
            FileDiff.twoFilesCommand(oldGuest, newGuest, ctx, start, max)
        } else {
            FileDiff.checkpointCommand(newGuest, checkpointId!!, ctx, start, max)
        }
        val result = linux.run(command, 60_000L)
        return when (val parsed = FileDiff.parse(result.output)) {
            is FileDiffResult.Failure -> ToolOutcome("对比文件失败：" + parsed.message, true)
            is FileDiffResult.Same -> {
                val title = if (oldGuest != null) {
                    "「" + oldGuest.removePrefix(ContainerFiles.HOME + "/") + "」与「" + relNew + "」"
                } else {
                    "检查点 $checkpointId 的快照与当前文件「$relNew」"
                }
                ToolOutcome("$title 完全一致，没有差异。")
            }
            is FileDiffResult.Diff -> formatFileDiff(parsed, oldGuest, checkpointId, relNew)
        }
    }

    private fun formatFileDiff(
        diff: FileDiffResult.Diff,
        oldGuest: String?,
        checkpointId: String?,
        relNew: String,
    ): ToolOutcome {
        val builder = StringBuilder()
        if (oldGuest != null) {
            val relOld = oldGuest.removePrefix(ContainerFiles.HOME + "/")
            builder.append("文件差异：").append(relOld).append(" → ").append(relNew).append('\n')
        } else {
            builder.append("文件差异：检查点 ").append(checkpointId).append(" 的快照 → 当前 ").append(relNew).append('\n')
        }
        if (!diff.oldExists) {
            if (oldGuest != null) builder.append("注意：旧文件不存在，以下差异视为整段新增。\n")
            else builder.append("注意：检查点快照中不存在该文件，以下差异视为整段新增。\n")
        }
        if (!diff.newExists) builder.append("注意：当前文件中不存在该路径，以下差异视为整段删除。\n")
        builder.append("差异统计：共 ").append(diff.totalLines).append(" 行，新增（+）")
            .append(diff.added).append(" 行，删除（-）").append(diff.removed).append(" 行\n")
        if (diff.offset >= diff.totalLines) {
            builder.append("offset=").append(diff.offset).append(" 超出差异总行数 ")
                .append(diff.totalLines).append("，没有更多内容。")
            return ToolOutcome(builder.toString())
        }
        if (diff.text.isNotBlank()) {
            builder.append(diff.text).append('\n').append('\n')
        } else {
            builder.append("（这次没有取到差异正文，请减小 max_lines 或稍后重试）\n\n")
        }
        val next = diff.offset + diff.shownLines
        if (next < diff.totalLines) {
            builder.append("已显示第 ").append(diff.offset + 1).append('-').append(next)
                .append(" 行（共 ").append(diff.totalLines).append(" 行）。继续读取请传 offset=")
                .append(next).append("。")
        } else {
            builder.append("已显示全部差异。")
        }
        val text = builder.toString()
        return if (text.length > 24_000) {
            ToolOutcome(text.take(24_000) + "\n…（本次差异输出过长已截断，请减小 context 或 max_lines 后重试）")
        } else {
            ToolOutcome(text)
        }
    }

    private suspend fun fetchPublicTextRetry(
        url: String,
        headers: Map<String, String>,
        method: String = "GET",
        body: String? = null,
        attempts: Int = 2,
        cookieJarPath: String? = null,
    ): String {
        var last: Throwable? = null
        val total = attempts.coerceAtLeast(1)
        for (index in 0 until total) {
            try {
                return fetchPublicText(url, headers, method, body, cookieJarPath)
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                last = error
                if (index < total - 1 && SearchFailureClassifier.isRetryable(error.message)) {
                    delay(700L * (index + 1))
                } else {
                    throw error
                }
            }
        }
        throw last ?: IllegalStateException("请求失败")
    }

    private suspend fun fetchPublicText(
        url: String,
        headers: Map<String, String>,
        method: String = "GET",
        body: String? = null,
        cookieJarPath: String? = null,
    ): String {
        ContainerHttp.validateHeaders(headers)?.let { throw IllegalArgumentException(it) }
        cookieJarPath?.takeIf { it.isNotBlank() }?.let { path ->
            ContainerHttp.validateCookieJarPath(path)?.let { throw IllegalArgumentException(it) }
        }
        val bodyBytes = body?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (bodyBytes > ContainerHttp.MAX_REQUEST_BODY_BYTES) throw IllegalArgumentException("请求正文过大")
        var current = parseHttpUri(url) ?: throw IllegalArgumentException("地址不合法")
        if (!isAllowedHttpUri(current)) throw IllegalArgumentException("地址不在允许范围")
        var currentMethod = method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
        var currentBody = body
        var hops = 0
        while (true) {
            val addresses = resolvePublicAddresses(current)
            val (response, error) = containerHttpOnce(current.toString(), currentMethod, currentBody, headers, addresses, cookieJarPath)
            if (response == null) throw IllegalStateException(error.ifEmpty { "请求失败" })
            val location = response.location
            if (response.status in redirectCodes && !location.isNullOrBlank()) {
                if (hops >= maxRedirects) throw IllegalStateException("重定向次数过多")
                val next = runCatchingCancellable { current.resolve(location.trim()) }.getOrNull()
                    ?: throw IllegalStateException("重定向地址无效")
                if (!isAllowedHttpUri(next)) throw IllegalStateException("重定向目标不在允许范围")
                if (response.status == 303 || (response.status in 301..302 && currentMethod == "POST")) {
                    currentMethod = "GET"
                    currentBody = null
                }
                current = next
                hops++
            } else if (response.status !in 200..299) {
                val detail = summarizeHttpErrorBody(response.body)
                val suffix = if (detail.isBlank()) "" else "：" + detail
                throw IllegalStateException("HTTP " + response.status + suffix)
            } else {
                return response.body
            }
        }
    }

    /** 从失败响应里提炼一段可读错误说明，保留上游给出的限流/风控原文便于归因 */
    private fun summarizeHttpErrorBody(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val fromJson = runCatching {
            val root = org.json.JSONObject(trimmed)
            val error = root.optJSONObject("error")
            error?.optString("message")?.trim()?.takeIf { it.isNotEmpty() }
                ?: root.optString("message").trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
        val source = fromJson?.ifBlank { trimmed } ?: trimmed
        return source
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(240)
    }

    private fun displayWorkPath(path: String): String = when {
        path == ContainerFiles.HOME -> "/root"
        path.startsWith(ContainerFiles.HOME + "/") -> path.removePrefix(ContainerFiles.HOME + "/")
        else -> path
    }

    private fun parseStatLine(line: String): StatEntry? {
        val parts = line.split("|", limit = 5)
        if (parts.size < 5) return null
        return StatEntry(
            mtime = parts[0].toLongOrNull() ?: 0L,
            type = parts[1],
            size = parts[2].toLongOrNull() ?: 0L,
            mode = parts[3],
            path = parts[4],
        )
    }

    private fun formatBytes(size: Long): String = when {
        size >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", size / (1024.0 * 1024.0))
        size >= 1024L -> String.format(Locale.ROOT, "%.1f KB", size / 1024.0)
        else -> size.toString() + " B"
    }

    private fun formatTime(epochSeconds: Long): String {
        if (epochSeconds <= 0L) return "未知"
        return runCatchingCancellable {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(epochSeconds * 1000L)) +
                "（" + epochSeconds + "）"
        }.getOrDefault(epochSeconds.toString())
    }

    private fun translateFileType(type: String): String {
        val lower = type.lowercase(Locale.ROOT)
        return when {
            lower.contains("directory") -> "目录"
            lower.contains("symbolic") || lower.contains("link") -> "符号链接"
            lower.contains("regular") || lower == "file" -> "普通文件"
            lower.contains("character") -> "字符设备"
            lower.contains("block") -> "块设备"
            lower.contains("fifo") || lower.contains("pipe") -> "管道"
            lower.contains("socket") -> "套接字"
            else -> type
        }
    }

    private suspend fun containerIsDirectory(guest: String): Boolean {
        val q = ContainerFiles.quote(guest)
        val result = linux.run("if [ -d $q ]; then echo D; else echo N; fi", 10_000L)
        return result.output.lines().any { it.trim() == "D" }
    }

    private suspend fun containerPathKind(guest: String): String {
        val q = ContainerFiles.quote(guest)
        val result = linux.run(
            "if [ -f $q ]; then echo F; elif [ -L $q ]; then echo L; elif [ -e $q ]; then echo O; else echo N; fi",
            10_000L,
        )
        return result.output.lines().map { it.trim() }.lastOrNull { it in setOf("F", "L", "O", "N") } ?: "N"
    }

    private suspend fun readPatchFile(guest: String): PatchRead {
        val result = linux.run(ContainerFiles.patchReadCommand(guest), 30_000L)
        if (result.exitCode != 0) {
            val out = result.output.trim()
            if (result.exitCode == 2 && out.contains("文件不存在")) {
                return PatchRead(ok = true, exists = false, content = null, error = null)
            }
            return PatchRead(
                ok = false,
                exists = false,
                content = null,
                error = out.ifEmpty { "退出码 " + result.exitCode }.take(400),
            )
        }
        val bytes = runCatchingCancellable { Base64.getMimeDecoder().decode(result.output.trim()) }.getOrNull()
            ?: return PatchRead(ok = false, exists = false, content = null, error = "文件内容无法解码")
        if (bytes.any { it == 0.toByte() }) {
            return PatchRead(ok = false, exists = false, content = null, error = "文件包含二进制内容，apply_patch 只处理文本")
        }
        val content = String(bytes, Charsets.UTF_8)
        if (!content.toByteArray(Charsets.UTF_8).contentEquals(bytes)) {
            return PatchRead(ok = false, exists = false, content = null, error = "文件不是有效的 UTF-8 文本")
        }
        return PatchRead(ok = true, exists = true, content = content, error = null)
    }

    private data class StatEntry(
        val mtime: Long,
        val type: String,
        val size: Long,
        val mode: String,
        val path: String,
    )

    private data class PatchRead(
        val ok: Boolean,
        val exists: Boolean,
        val content: String?,
        val error: String?,
    )

    private fun sqlLiteral(value: String): String = "'" + value.replace("'", "''") + "'"

    /** 宿主侧追加最近 shell 命令与输出摘要到 shell-history.log，供模型复盘核对；全部容错不影响主流程 */
    private suspend fun recordShellHistory(command: String, exitCode: Int, cleanOutput: String) {
        runCatching {
            withContext(Dispatchers.IO) {
                val workspaceId = currentWorkspaceId()
                val taskId = currentTaskId()
                val workDir = linux.workDir(workspaceId)
                synchronized(SHELL_HISTORY_LOCK) {
                    val existingFile = File(
                        File(ScratchWorkspace.taskDir(workDir, taskId), ScratchWorkspace.LOGS_DIR),
                        "shell-history.log",
                    )
                    val existing = if (existingFile.isFile) existingFile.readText(Charsets.UTF_8) else ""
                    val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                    val entry = "--- $stamp exit=$exitCode ---\n$ " + command.replace('\n', ' ').take(160) + "\n" + cleanOutput.take(2_000) + "\n"
                    val combined = (existing + entry).let { text ->
                        if (text.length > 256 * 1024) text.takeLast(192 * 1024) else text
                    }
                    ScratchWorkspace.writeScratchLog(workDir, taskId, "shell-history.log", combined)
                }
            }
        }
    }

    /** 把过长的工具输出写入当前任务的临时目录 logs/，返回宿主文件；失败时返回 null 不影响原结果 */
    private suspend fun spillToolOutput(kind: String, content: String): File? = withContext(Dispatchers.IO) {
        runCatching {
            val workspaceId = currentWorkspaceId()
            val taskId = currentTaskId()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val file = ScratchWorkspace.writeScratchLog(
                workDir = linux.workDir(workspaceId),
                taskId = taskId,
                fileName = "$kind-$stamp.log",
                content = content,
            )
            WizardLogger.i("AgentToolHost", "工具输出过长已落盘：${file.absolutePath}")
            file
        }.getOrNull()
    }

    private suspend fun scratchContainerLogPath(file: File): String {
        val taskId = currentTaskId()
        return ScratchWorkspace.containerPath(taskId) + "/" + ScratchWorkspace.LOGS_DIR + "/" + file.name
    }

    /** 给过长工具输出加上明确的截断提示与恢复建议，避免静默截断让模型误以为拿到了完整内容 */
    private fun clipToolBody(
        body: String,
        limit: Int,
        captureTruncated: Boolean = false,
        hint: String = "",
        preferTail: Boolean = false,
    ): String {
        val safeLimit = limit.coerceAtLeast(256)
        val rawLength = body.length
        if (!captureTruncated && rawLength <= safeLimit) return body
        val cut = if (preferTail) {
            val headBudget = (safeLimit * 3) / 10
            val tailBudget = (safeLimit * 5) / 10
            body.take(headBudget).trimEnd() +
                "\n…（中段已省略，保留头尾；末尾包含退出汇总与报错详情）…\n" +
                body.takeLast(tailBudget).trimStart()
        } else {
            body.take(safeLimit).trimEnd()
        }
        val reason = if (captureTruncated) {
            "输出超过容器捕获上限（64KB），仅返回前 $safeLimit 字符"
        } else {
            "原始约 $rawLength 字符，仅返回前 $safeLimit 字符"
        }
        return buildString {
            append(cut)
            append("\n\n…（输出已截断：").append(reason)
            if (hint.isNotBlank()) append("；").append(hint)
            append("）")
        }
    }

    private fun formatByteSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private data class CreatedCheckpoint(val id: String, val sizeBytes: Long)

    /** 一个后台任务：会话关闭动作、累计输出和结束状态都由宿主保存（覆盖 proot-rs 与 qemu-vm 两种引擎） */
    private class BackgroundJob(
        val id: String,
        val command: String,
        val logPath: String,
        val engine: RuntimeEngine,
        val startedAt: Long,
        val closeSession: () -> Unit,
    ) {
        val logBuffer = JobLogBuffer(JOB_BUFFER_CHARS)

        @Volatile
        var status: String = STATUS_RUNNING
            private set

        @Volatile
        var exitCode: Int? = null
            private set

        @Volatile
        var error: String? = null
            private set

        @Volatile
        var finishedAt: Long? = null
            private set

        @Synchronized
        fun append(text: String) {
            if (text.isEmpty()) return
            logBuffer.append(text.replace("\r\n", "\n"))
        }

        @Synchronized
        fun markExited(code: Int) {
            if (status != STATUS_RUNNING) return
            exitCode = code
            status = if (code == 0) STATUS_COMPLETED else STATUS_FAILED
            finishedAt = System.currentTimeMillis()
        }

        @Synchronized
        fun markFailed(message: String) {
            if (status != STATUS_RUNNING) return
            status = STATUS_FAILED
            error = message
            exitCode = exitCode ?: -1
            finishedAt = System.currentTimeMillis()
        }

        @Synchronized
        fun markStopped() {
            if (status != STATUS_RUNNING) return
            status = STATUS_STOPPED
            finishedAt = System.currentTimeMillis()
        }

        fun statusLabel(): String = when (status) {
            STATUS_RUNNING -> "运行中（running）"
            STATUS_COMPLETED -> "已完成（completed）"
            STATUS_FAILED -> "失败（failed）"
            STATUS_STOPPED -> "已停止（stopped）"
            else -> status
        }

        companion object {
            const val STATUS_RUNNING = "running"
            const val STATUS_COMPLETED = "completed"
            const val STATUS_FAILED = "failed"
            const val STATUS_STOPPED = "stopped"
        }
    }

    private companion object {
        private val SHELL_HISTORY_LOCK = Any()
        const val JOB_DIR = "/root/.wizard/jobs"
        const val TODO_FILE = "/root/.wizard/todo.json"
        const val MAX_ACTIVE_JOBS = 6
        const val MAX_RETAINED_JOBS = 30
        const val JOB_BUFFER_CHARS = 128 * 1024
    }
}
