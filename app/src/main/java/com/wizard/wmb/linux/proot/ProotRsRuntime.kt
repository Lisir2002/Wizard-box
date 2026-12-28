package com.wizard.wmb.linux.proot

import com.wizard.wmb.linux.LinuxEnv
import com.wizard.wmb.linux.LinuxEnvState
import com.wizard.wmb.linux.LinuxEvent
import com.wizard.wmb.linux.LinuxSession
import com.wizard.wmb.linux.WorkspaceContext
import com.wizard.wmb.linux.runtime.EnginePreference
import com.wizard.wmb.linux.runtime.ExecEvent
import com.wizard.wmb.linux.runtime.ExecExit
import com.wizard.wmb.linux.runtime.ExecRequest
import com.wizard.wmb.linux.runtime.ExecSession
import com.wizard.wmb.linux.runtime.FileStat
import com.wizard.wmb.linux.runtime.JobInfo
import com.wizard.wmb.linux.runtime.JobState
import com.wizard.wmb.linux.runtime.LinuxRuntime
import com.wizard.wmb.linux.runtime.PackageProbeResult
import com.wizard.wmb.linux.runtime.PortForwardRequest
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.PreparePhase
import com.wizard.wmb.linux.runtime.ProcessInfo
import com.wizard.wmb.linux.runtime.PtyRequest
import com.wizard.wmb.linux.runtime.PtySession
import com.wizard.wmb.linux.runtime.RuntimeEngine
import com.wizard.wmb.linux.runtime.RuntimeErrorCode
import com.wizard.wmb.linux.runtime.RuntimeInspection
import com.wizard.wmb.linux.runtime.RuntimeLogEntry
import com.wizard.wmb.linux.runtime.RuntimeState
import com.wizard.wmb.linux.runtime.ServiceAction
import com.wizard.wmb.linux.runtime.ServiceInfo
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import com.wizard.wmb.linux.qemu.AndroidWorkspaceShareManager
import com.wizard.wmb.linux.runtime.WorkspaceLockMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * 极速模式（proot-rs）对 LinuxRuntime 的适配器。
 *
 * 包裹现有 [LinuxEnv]：不改变现有工具默认执行路径；会话仍跑在隔离服务内，记忆库继续由本引擎独占。
 */
class ProotRsRuntime(
    private val env: LinuxEnv,
    private val scope: CoroutineScope,
    private val diagnosticsDir: File,
) : LinuxRuntime {

    override val engine: RuntimeEngine = RuntimeEngine.PROOT_RS
    private val _state = MutableStateFlow<RuntimeState>(mapEnvState(env.state.value))
    override val state: StateFlow<RuntimeState> = _state.asStateFlow()
    private val sessions = ConcurrentHashMap<String, LinuxSession>()

    init {
        scope.launch(Dispatchers.IO) {
            env.state.collect { envState ->
                val mapped = mapEnvState(envState)
                val current = _state.value
                // 用户主动 stop 后保持 Stopped，不因环境仍已安装而自动回到 Ready
                if (current is RuntimeState.Stopped && mapped is RuntimeState.Ready) return@collect
                _state.value = mapped
            }
        }
    }

    private fun mapEnvState(value: LinuxEnvState): RuntimeState = when (value) {
        LinuxEnvState.Ready -> RuntimeState.Ready(
            startedAtMs = 0L,
            imageVersion = env.rootfsVersion(),
            workspaceMode = WorkspaceShareMode.LOCAL,
        )

        LinuxEnvState.Absent -> RuntimeState.NotInstalled
        is LinuxEnvState.Paused -> RuntimeState.Stopped(System.currentTimeMillis())
        is LinuxEnvState.Installing -> RuntimeState.Preparing(PreparePhase.VERIFYING_IMAGES, value.phase.label)
        is LinuxEnvState.Failed -> RuntimeState.Error(
            code = RuntimeErrorCode.IMAGE_CORRUPT,
            message = value.message,
            recoverable = true,
        )
    }

    override suspend fun start(): Result<Unit> = withContext(Dispatchers.IO) {
        env.refreshState()
        if (env.isReady()) {
            _state.value = RuntimeState.Ready(
                startedAtMs = System.currentTimeMillis(),
                imageVersion = env.rootfsVersion(),
                workspaceMode = WorkspaceShareMode.LOCAL,
            )
            Result.success(Unit)
        } else {
            _state.value = RuntimeState.NotInstalled
            Result.failure(IllegalStateException("极速模式环境尚未安装，请先在 Linux 环境页下载环境包"))
        }
    }

    override suspend fun stop(graceful: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        _state.value = RuntimeState.Stopped(System.currentTimeMillis())
        Result.success(Unit)
    }

    override suspend fun exec(request: ExecRequest): Result<ExecSession> = withContext(Dispatchers.IO) {
        try {
            if (!env.isReady()) throw IllegalStateException("极速模式环境尚未安装")
            val script = buildScript(request.command, request.cwd, request.env, request.workspaceId)
            val session = withContext(WorkspaceContext(request.workspaceId)) {
                env.openCommand(
                    command = script,
                    capture = request.timeoutMs != null,
                    fakeRoot = true,
                    keepAlive = false,
                )
            } ?: throw IllegalStateException("隔离服务当前不可用，命令未执行（不会退回应用主进程运行）")
            sessions[session.id] = session
            Result.success(ProotExecSession(session, scope, sessions))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun openPty(request: PtyRequest): Result<PtySession> = withContext(Dispatchers.IO) {
        try {
            if (!env.isReady()) throw IllegalStateException("极速模式环境尚未安装")
            val useDefaultShell = request.command.isEmpty() ||
                request.command == listOf("/bin/bash", "-l") ||
                request.command == listOf("/bin/sh", "-l")
            val session = if (useDefaultShell) {
                env.openInteractive(request.cols, request.rows, request.workspaceId)
            } else {
                val script = buildScript(request.command, request.cwd, request.env, request.workspaceId)
                withContext(WorkspaceContext(request.workspaceId)) {
                    env.openCommand(script, capture = false, fakeRoot = true, keepAlive = false)
                }
            } ?: throw IllegalStateException("隔离服务当前不可用，无法打开极速模式终端")
            sessions[session.id] = session
            Result.success(ProotExecSession(session, scope, sessions))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun listJobs(): List<JobInfo> = sessions.values.map { session ->
        JobInfo(
            jobId = session.id,
            engine = RuntimeEngine.PROOT_RS,
            workspaceId = "default",
            command = emptyList(),
            cwd = "/root",
            pid = 0,
            tty = true,
            startedAtMs = 0L,
            state = if (session.isFinished()) JobState.EXITED else JobState.RUNNING,
        )
    }

    override suspend fun attachJob(jobId: String): Result<ExecSession> {
        val session = sessions[jobId] ?: return Result.failure(NoSuchElementException("会话不存在：$jobId"))
        return Result.success(ProotExecSession(session, scope, sessions))
    }

    override suspend fun signalJob(jobId: String, signal: String): Result<Unit> {
        val session = sessions[jobId] ?: return Result.failure(NoSuchElementException("会话不存在：$jobId"))
        return runCatching { session.close(); sessions.remove(jobId); Unit }
    }

    override suspend fun inspect(): RuntimeInspection {
        val current = _state.value
        return RuntimeInspection(
            engine = RuntimeEngine.PROOT_RS,
            state = current,
            imageVersion = env.rootfsVersion(),
            dataFormatVersion = 1,
            startedAtMs = (current as? RuntimeState.Ready)?.startedAtMs,
            uptimeMs = null,
            memoryTotalBytes = null,
            memoryAvailableBytes = null,
            diskSystemBytes = null,
            diskDataUsedBytes = null,
            diskDataTotalBytes = null,
            workspaceMode = WorkspaceShareMode.LOCAL,
            workspaceMounted = env.workDir.isDirectory,
            ports = emptyList(),
            lastError = current as? RuntimeState.Error,
        )
    }

    /** 用户项目服务由 QEMU VM 独占，极速模式不提供也不允许修改。 */
    override suspend fun listServices(): List<ServiceInfo> = emptyList()

    override suspend fun serviceAction(name: String, action: ServiceAction): Result<ServiceInfo> =
        Result.failure(IllegalStateException("用户项目服务由虚拟机模式独占，极速模式不支持 $name 的 ${action.name}"))

    override suspend fun listPorts(): List<PortRule> = emptyList()

    override suspend fun addPortForward(request: PortForwardRequest): Result<PortRule> =
        Result.failure(IllegalStateException("持久端口转发由虚拟机模式管理；极速模式临时监听请直接登记 PortRegistry"))

    override suspend fun removePortForward(id: String): Result<Unit> =
        Result.failure(IllegalStateException("极速模式不管理持久端口转发规则"))

    override suspend fun probePackage(name: String): PackageProbeResult {
        if (!SAFE_PACKAGE_NAME.matches(name)) {
            return PackageProbeResult(name, RuntimeEngine.PROOT_RS, false, source = "proot-rootfs-db")
        }
        val result = runCatching {
            withContext(WorkspaceContext("default")) {
                env.run("apk info -e '$name' >/dev/null 2>&1 && apk info -v '$name' 2>/dev/null | head -n 1", 10_000)
            }
        }.getOrNull()
        val version = result?.output?.trim()?.takeIf { result.exitCode == 0 && it.isNotBlank() }
        return PackageProbeResult(
            name = name,
            engine = RuntimeEngine.PROOT_RS,
            installed = result?.exitCode == 0,
            version = version,
            source = "proot-rootfs-db",
        )
    }

    override suspend fun probeProcess(pattern: String): List<ProcessInfo> = emptyList()

    override suspend fun probeListening(port: Int, proto: String): Boolean {
        if (port !in 1..65535) return false
        val flag = if (proto.equals("udp", ignoreCase = true)) "-lun" else "-ltn"
        val result = runCatching {
            env.run("netstat $flag 2>/dev/null | grep -q ':$port '", 5_000)
        }.getOrNull() ?: return false
        return result.exitCode == 0
    }

    override suspend fun stat(path: String): FileStat? {
        val mapped = mapPath(path) ?: return null
        if (!mapped.exists() && !Files.isSymbolicLink(mapped.toPath())) return null
        val isLink = Files.isSymbolicLink(mapped.toPath())
        return FileStat(
            path = path,
            name = mapped.name,
            isDirectory = mapped.isDirectory,
            isSymlink = isLink,
            size = if (mapped.isFile) mapped.length() else 0L,
            modifiedAtMs = mapped.lastModified().takeIf { it > 0 },
        )
    }

    override suspend fun list(path: String): List<FileStat> {
        val mapped = mapPath(path) ?: return emptyList()
        val children = mapped.listFiles() ?: return emptyList()
        return children.map { file ->
            FileStat(
                path = path.trimEnd('/') + "/" + file.name,
                name = file.name,
                isDirectory = file.isDirectory,
                isSymlink = Files.isSymbolicLink(file.toPath()),
                size = if (file.isFile) file.length() else 0L,
                modifiedAtMs = file.lastModified().takeIf { it > 0 },
            )
        }
    }

    override suspend fun readBytes(path: String, offset: Long, limit: Int): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val mapped = mapPath(path) ?: error("无法映射路径：$path")
            if (!mapped.isFile) error("不是普通文件：$path")
            RandomAccessFile(mapped, "r").use { raf ->
                val len = if (limit < 0) (raf.length() - offset).coerceAtLeast(0) else limit.toLong().coerceAtMost(raf.length() - offset)
                if (len <= 0) return@runCatching ByteArray(0)
                raf.seek(offset)
                val out = ByteArray(len.toInt())
                raf.readFully(out)
                out
            }
        }
    }

    override suspend fun writeBytes(path: String, bytes: ByteArray, append: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val mapped = mapPath(path) ?: error("无法映射路径：$path")
            mapped.parentFile?.mkdirs()
            RandomAccessFile(mapped, if (append && mapped.exists()) "rw" else "rw").use { raf ->
                if (append) raf.seek(raf.length()) else raf.setLength(0)
                raf.write(bytes)
            }
            Unit
        }
    }

    override suspend fun logs(tail: Int): List<RuntimeLogEntry> = emptyList()

    override suspend fun exportDiagnostics(): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            diagnosticsDir.mkdirs()
            val file = File(diagnosticsDir, "wmb-proot-" + System.currentTimeMillis() + ".txt")
            file.writeText(
                buildString {
                    appendLine("engine=proot-rs")
                    appendLine("state=${_state.value}")
                    appendLine("rootfsVersion=${env.rootfsVersion()}")
                    appendLine("workspace=${env.workDir.absolutePath}")
                    appendLine("rootfs=${env.rootfsDirectory().absolutePath}")
                },
            )
            file
        }
    }

    private fun mapPath(path: String): File? {
        if (path.isBlank()) return null
        val normalized = "/" + path.trim().trimStart('/')
        val workspaceId = env.activeWorkspaceId
        if (normalized == "/root") return env.workDir(workspaceId)
        if (normalized.startsWith("/root/")) return File(env.workDir(workspaceId), normalized.removePrefix("/root/"))
        if (normalized == "/tmp") return env.workspaceTmpDir(workspaceId)
        if (normalized.startsWith("/tmp/")) return File(env.workspaceTmpDir(workspaceId), normalized.removePrefix("/tmp/"))
        val rootfs = env.rootfsDirectory().canonicalFile
        val candidate = File(rootfs, normalized.trimStart('/')).canonicalFile
        // 防越界：proot rootfs 内解析后的真实路径必须仍在 rootfs 目录里
        if (candidate != rootfs && !candidate.path.startsWith(rootfs.path + File.separator)) return null
        return candidate
    }

    private fun buildScript(
        command: List<String>,
        cwd: String?,
        env: Map<String, String>,
        workspaceId: String,
    ): String {
        require(command.isNotEmpty()) { "command 不能为空" }
        val guestRoot = "/root"
        val resolvedCwd = when {
            cwd.isNullOrBlank() -> guestRoot
            cwd.startsWith("/") -> cwd
            else -> "$guestRoot/$cwd"
        }
        val sb = StringBuilder()
        sb.append("cd ").append(shellQuote(resolvedCwd)).append(" || exit 1; ")
        sb.append("export HOME=/root; ")
        env.forEach { (key, value) ->
            if (key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
                sb.append("export ").append(key).append("=").append(shellQuote(value)).append("; ")
            }
        }
        sb.append("exec ").append(command.joinToString(" ") { shellQuote(it) })
        return sb.toString()
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {
        private val SAFE_PACKAGE_NAME = Regex("[A-Za-z0-9._+-]{1,128}")
    }
}

/** 把现有 LinuxSession 包装成统一 ExecSession。 */
private class ProotExecSession(
    private val session: LinuxSession,
    scope: CoroutineScope,
    private val sessions: ConcurrentHashMap<String, LinuxSession>,
) : PtySession {
    override val id: String = session.id
    override val engine: RuntimeEngine = RuntimeEngine.PROOT_RS
    override val jobId: String? = session.id
    private val channel = Channel<ExecEvent>(Channel.UNLIMITED)
    override val events: Flow<ExecEvent> = channel.receiveAsFlow()
    private val exitDeferred = CompletableDeferred<ExecExit>()

    init {
        scope.launch(Dispatchers.IO) {
            try {
                session.events.collect { event ->
                    when (event) {
                        is LinuxEvent.Output -> channel.trySend(ExecEvent.Stdout(event.bytes))
                        is LinuxEvent.Exit -> {
                            channel.trySend(ExecEvent.Exited(event.code))
                            exitDeferred.complete(ExecExit(event.code))
                        }

                        is LinuxEvent.Failure -> {
                            channel.trySend(ExecEvent.Error("EXEC_FAILED", event.message))
                            exitDeferred.complete(ExecExit(-1))
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                channel.trySend(ExecEvent.Error("EXEC_FAILED", t.message ?: t.javaClass.simpleName))
                exitDeferred.complete(ExecExit(-1))
            } finally {
                channel.close()
                sessions.remove(session.id)
            }
        }
    }

    override suspend fun writeStdin(bytes: ByteArray) = withContext(Dispatchers.IO) { session.write(bytes) }

    override suspend fun closeStdin() = Unit

    override suspend fun resize(cols: Int, rows: Int) = withContext(Dispatchers.IO) { session.resize(cols, rows) }

    override suspend fun signal(signal: String) {
        if (signal.equals("KILL", ignoreCase = true) || signal.equals("TERM", ignoreCase = true)) {
            session.close()
        }
    }

    override suspend fun awaitExit(): ExecExit = exitDeferred.await()

    override suspend fun cancel() {
        session.close()
    }
}