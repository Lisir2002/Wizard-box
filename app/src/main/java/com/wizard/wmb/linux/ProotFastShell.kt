package com.wizard.wmb.linux

import android.content.Context
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 新框架的 proot-rs 极速引擎执行面。
 *
 * 直接在本应用进程里通过原生 proot 启动 rootfs 命令，不再经过旧的 :linux 隔离
 * Service/Binder 框架；工作区与 QEMU 共用 [WorkspaceStore] 的同一份目录。
 */
class ProotFastShell(
    private val context: Context,
    private val rootfs: RootfsStore,
    private val workspace: WorkspaceStore,
) : SessionTransport {

    private val nativeDir: String get() = context.applicationInfo.nativeLibraryDir
    private val sessions = ConcurrentHashMap<String, DirectSession>()

    fun buildCommand(
        command: List<String>,
        fakeRoot: Boolean = true,
        workspaceId: String = WorkspaceDefaults.DEFAULT_ID,
        extraBinds: List<String> = emptyList(),
    ): Pair<List<String>, Map<String, String>> {
        val proot = File(nativeDir, "libproot.so").absolutePath
        val workDir = workspace.workspaceDir(workspaceId).absolutePath
        val tmpDir = workspace.tmpDir(workspaceId).absolutePath
        val argv = buildList {
            add(proot)
            add("--rootfs=" + rootfs.rootfsDir.absolutePath)
            add("--bind=/dev")
            add("--bind=" + workDir + ":/root")
            add("--bind=" + tmpDir + ":/tmp")
            val resolv = rootfs.resolvConfFile
            if (resolv.isFile) add("--bind=" + resolv.absolutePath + ":/etc/resolv.conf")
            extraBinds.forEach { add("--bind=" + it) }
            if (fakeRoot) add("-0")
            add("-w")
            add("/root")
            addAll(command)
        }
        val env = mapOf(
            "PROOT_LOADER" to File(nativeDir, "libproot-loader.so").absolutePath,
            "LD_LIBRARY_PATH" to nativeDir,
            "PROOT_TMP_DIR" to tmpDir,
            "PROOT_NO_SECCOMP" to "1",
            "HOME" to "/root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
        )
        return argv to env
    }

    suspend fun open(
        argv: List<String>,
        cols: Int,
        rows: Int,
        capture: Boolean,
        fakeRoot: Boolean = true,
        workspaceId: String = WorkspaceDefaults.DEFAULT_ID,
        keepAlive: Boolean = false,
        extraBinds: List<String> = emptyList(),
    ): LinuxSession? = withContext(Dispatchers.IO) {
        if (!rootfs.prepareDirs()) return@withContext null
        if (!workspace.prepare(workspaceId)) return@withContext null
        val hostCwd = workspace.workspaceDir(workspaceId).absolutePath
        val (prootArgv, env) = buildCommand(argv, fakeRoot = fakeRoot, workspaceId = workspaceId, extraBinds = extraBinds)
        val envp = env.entries.map { (key, value) -> key + "=" + value }.toTypedArray()
        val started = runCatching {
            NativeExec.spawn(prootArgv.toTypedArray(), envp, hostCwd, cols, rows)
        }.getOrNull()
        if (started == null || started.size < 2) {
            WizardLogger.w("ProotFastShell", "native proot 启动失败，nativeLoaded=${NativeExec.loaded}")
            return@withContext null
        }
        val id = "fast-" + System.currentTimeMillis() + "-" + started[0]
        val pid = started[0]
        val fd = started[1]
        val session = LinuxSession(id, this@ProotFastShell, LinuxSession.MODE_LOCAL, capture)
        sessions[id] = DirectSession(id, pid, fd)
        Thread({ pump(id, pid, fd, session) }, "proot-fast-pump").start()
        session
    }

    private fun pump(id: String, pid: Int, fd: Int, session: LinuxSession) {
        val buffer = ByteArray(8 * 1024)
        try {
            while (true) {
                val read = NativeExec.read(fd, buffer, 0, buffer.size, 200)
                if (read > 0) {
                    session.deliver(LinuxEvent.Output(buffer.copyOf(read)))
                } else if (read == -2) {
                    session.deliver(LinuxEvent.Exit(NativeExec.waitFor(pid)))
                    break
                } else if (read == -1) {
                    continue
                } else {
                    break
                }
            }
        } catch (error: Throwable) {
            runCatching { session.deliver(LinuxEvent.Failure("读取会话输出失败：" + (error.message ?: "未知原因"))) }
        } finally {
            sessions.remove(id)
            runCatching { NativeExec.closeFd(fd) }
        }
    }

    override fun write(id: String, data: ByteArray) {
        val session = sessions[id] ?: return
        var offset = 0
        while (offset < data.size) {
            val written = NativeExec.write(session.fd, data, offset, data.size - offset)
            if (written <= 0) break
            offset += written
        }
    }

    override fun resize(id: String, cols: Int, rows: Int) {
        val session = sessions[id] ?: return
        NativeExec.resize(session.fd, cols, rows)
    }

    override fun close(id: String) {
        val session = sessions.remove(id) ?: return
        runCatching { NativeExec.signal(session.pid, 15) }
        runCatching { NativeExec.closeFd(session.fd) }
    }

    /** 关掉全部直接会话（应用退出或框架停止时调用） */
    fun closeAll() {
        sessions.keys.toList().forEach(::close)
    }

    private class DirectSession(val id: String, val pid: Int, val fd: Int)
}
