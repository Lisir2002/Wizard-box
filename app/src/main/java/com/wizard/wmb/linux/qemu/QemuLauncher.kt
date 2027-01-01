package com.wizard.wmb.linux.qemu

import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.wizard.wmb.linux.runtime.PortRule
import com.wizard.wmb.linux.runtime.RuntimeConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class QemuLaunchSpec(
    val executable: File,
    val argv: List<String>,
    val env: Map<String, String>,
    val qmpSocket: File,
    val agentSocket: File,
    val serialLog: File,
    val workingDir: File,
    val qemuLog: File = File(serialLog.parentFile, "qemu.log"),
)

interface QemuProcess {
    val pid: Int
    val startedAtMs: Long
    val exitCodeFlow: StateFlow<Int?>
    val stderrTail: StateFlow<String>
}

interface QemuLauncher {
    fun buildSpec(
        config: RuntimeConfig,
        paths: VmPaths,
        portRules: List<PortRule>,
        shareRoot: File,
    ): QemuLaunchSpec

    suspend fun start(spec: QemuLaunchSpec): QemuProcess
    suspend fun stop(process: QemuProcess, graceful: Boolean, timeoutMs: Long = 15_000)
}

/**
 * Android 7（API 24/25）的 bionic libc 缺少预编译 QEMU/slirp 引用的少量 API 26 符号。
 * 在这些系统上把随包的 [libwmb_android7shim.so] 注入 LD_PRELOAD；Android 8.0+ 保持原样。
 */
internal fun withAndroid7QemuShimEnv(
    binaryDir: File,
    env: Map<String, String>,
    sdkInt: Int,
): Map<String, String> {
    if (sdkInt < Build.VERSION_CODES.N || sdkInt >= Build.VERSION_CODES.O) return env
    val shim = File(binaryDir, "libwmb_android7shim.so")
    if (!shim.isFile) return env
    val existing = env["LD_PRELOAD"].orEmpty()
    val preload = if (existing.isBlank()) shim.absolutePath else shim.absolutePath + ":" + existing
    return env + ("LD_PRELOAD" to preload)
}

class AndroidQemuLauncher(
    private val binaryDir: File,
    private val homeDir: File,
    private val tmpDir: File,
) : QemuLauncher {

    override fun buildSpec(
        config: RuntimeConfig,
        paths: VmPaths,
        portRules: List<PortRule>,
        shareRoot: File,
    ): QemuLaunchSpec {
        val exe = File(binaryDir, "libqemu-system-aarch64.so")
        val imagesDir = File(paths.imagesDir, activeVersion(paths))
        val kernel = File(imagesDir, "vmlinuz")
        val initramfs = File(imagesDir, "initramfs.cpio")
        val tbSize = config.tbSizeMb?.takeIf { it > 0 } ?: 256
        val argv = buildList {
            add(exe.absolutePath)
            addAll(listOf("-machine", "virt"))
            addAll(listOf("-accel", "tcg,thread=multi,tb-size=$tbSize"))
            addAll(listOf("-cpu", "max,pauth-impdef=on"))
            addAll(listOf("-smp", config.vcpu.coerceAtLeast(1).toString()))
            addAll(listOf("-m", config.memoryMb.coerceAtLeast(256).toString()))
            addAll(listOf("-kernel", kernel.absolutePath))
            addAll(listOf("-initrd", initramfs.absolutePath))
            addAll(listOf("-append", KERNEL_CMDLINE))
            addAll(
                listOf(
                    "-drive",
                    "if=none,id=sys,file=${paths.systemDisk.absolutePath},format=raw,cache=writeback,discard=unmap,aio=threads",
                    "-device", "virtio-blk-device,drive=sys",
                    "-drive",
                    "if=none,id=data,file=${paths.dataDisk.absolutePath},format=raw,cache=writeback,discard=unmap,aio=threads",
                    "-device", "virtio-blk-device,drive=data",
                ),
            )
            addAll(
                listOf(
                    "-netdev", "user,id=net0,net=10.0.2.0/24,host=10.0.2.2,dhcpstart=10.0.2.15",
                    "-device", "virtio-net-device,netdev=net0",
                ),
            )
            addAll(
                listOf(
                    "-virtfs",
                    "local,path=${shareRoot.absolutePath},mount_tag=hostshare,security_model=none,id=hostshare",
                ),
            )
            addAll(
                listOf(
                    "-chardev", "socket,id=agent,path=${paths.agentSocket.absolutePath},server=on,wait=off",
                    "-device", "virtio-serial-device",
                    "-device", "virtserialport,chardev=agent,name=${VmPathConstants.AGENT_PORT_NAME}",
                ),
            )
            addAll(listOf("-device", "virtio-rng-device"))
            addAll(listOf("-device", "virtio-balloon-device"))
            addAll(listOf("-display", "none"))
            addAll(listOf("-serial", "file:${paths.serialLog.absolutePath}"))
            addAll(listOf("-qmp", "unix:${paths.qmpSocket.absolutePath},server=on,wait=off"))
        }
        return QemuLaunchSpec(
            executable = exe,
            argv = argv,
            env = mapOf(
                "HOME" to homeDir.absolutePath,
                "TMPDIR" to tmpDir.absolutePath,
                "LD_LIBRARY_PATH" to binaryDir.absolutePath,
            ),
            qmpSocket = paths.qmpSocket,
            agentSocket = paths.agentSocket,
            serialLog = paths.serialLog,
            workingDir = paths.runDir,
            qemuLog = paths.qemuLog,
        )
    }

    override suspend fun start(spec: QemuLaunchSpec): QemuProcess = withContext(Dispatchers.IO) {
        if (!spec.executable.isFile) {
            throw IllegalStateException("APK 未内置 ${spec.executable.name}")
        }
        if (!spec.executable.canExecute()) {
            throw IllegalStateException("QEMU 可执行文件没有执行权限：${spec.executable.absolutePath}")
        }
        spec.workingDir.mkdirs()
        spec.qemuLog.parentFile?.mkdirs()
        val pb = ProcessBuilder(spec.argv)
            .directory(spec.workingDir)
            .redirectErrorStream(true)
        val launchEnv = withAndroid7QemuShimEnv(binaryDir, spec.env, Build.VERSION.SDK_INT)
        launchEnv.forEach { (key, value) -> pb.environment()[key] = value }
        val process = pb.start()
        val exitFlow = MutableStateFlow<Int?>(null)
        val tailFlow = MutableStateFlow("")
        val startedAt = System.currentTimeMillis()
        // Android 7 不支持 ProcessBuilder.Redirect，由宿主线程接管合并后的标准输出并追加到 qemu.log
        Thread({
            runCatching {
                process.inputStream.use { input ->
                    FileOutputStream(spec.qemuLog, true).use { output ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            exitFlow.value = code
            tailFlow.value = runCatching { spec.qemuLog.readText().takeLast(4000) }.getOrDefault("")
        }, "wmb-qemu-wait").start()
        val holder = object : QemuProcess {
            override val pid: Int = resolvePid(process)
            override val startedAtMs: Long = startedAt
            override val exitCodeFlow: StateFlow<Int?> = exitFlow.asStateFlow()
            override val stderrTail: StateFlow<String> = tailFlow.asStateFlow()
        }
        processHolder[holder.pid] = process
        holder
    }

    override suspend fun stop(process: QemuProcess, graceful: Boolean, timeoutMs: Long) = withContext(Dispatchers.IO) {
        val ref = processHolder[process.pid]
        if (ref == null) return@withContext
        if (graceful) {
            val waited = runCatching { waitForMillis(ref, timeoutMs) }.getOrDefault(false)
            if (waited) {
                processHolder.remove(process.pid)
                return@withContext
            }
        }
        runCatching { ref.destroy() }
        val exited = runCatching { waitForMillis(ref, 2_000L) }.getOrDefault(false)
        if (!exited) {
            forceDestroy(ref, process.pid)
            runCatching { waitForMillis(ref, 2_000L) }
        }
        processHolder.remove(process.pid)
    }

    /** Process.waitFor(timeout, unit) 需要 API 26；用 exitValue 轮询兼容 Android 7。 */
    private fun waitForMillis(process: Process, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) return runCatching { process.exitValue(); true }.getOrDefault(false)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            if (runCatching { process.exitValue(); true }.getOrDefault(false)) return true
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(25L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    private fun forceDestroy(process: Process, pid: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { process.destroyForcibly() }
                .onFailure { runCatching { process.destroy() } }
        } else {
            // Android 7 没有 Process.destroyForcibly()，对真实子进程直接发 SIGKILL
            if (pid > 0) runCatching { Os.kill(pid, OsConstants.SIGKILL) }
            runCatching { process.destroy() }
        }
    }

    private fun activeVersion(paths: VmPaths): String = runCatching {
        val manifest = org.json.JSONObject(paths.manifestFile.readText())
        manifest.optString("activeSystemVersion").ifBlank { "rootfs" }
    }.getOrDefault("rootfs")

    /** Android 的 java.lang.Process 没有公开 pid()；反射读取 UnixProcess.pid，失败时用稳定合成值作内部句柄。 */
    private fun resolvePid(process: Process): Int {
        var clazz: Class<*>? = process.javaClass
        while (clazz != null) {
            val field = runCatching { clazz.getDeclaredField("pid") }.getOrNull()
            if (field != null) {
                runCatching {
                    field.isAccessible = true
                    return (field.get(process) as Number).toInt()
                }
            }
            clazz = clazz.superclass
        }
        return -syntheticPid.incrementAndGet()
    }

    companion object {
        // quiet + loglevel=3 保留错误/紧急日志与串口探针，但抑制启动期海量 info 输出，减少 TCG 串口开销。
        const val KERNEL_CMDLINE = "console=ttyAMA0 rdinit=/init quiet loglevel=3 net.ifnames=0 mitigations=off arm64.nompam"
        private val processHolder = java.util.concurrent.ConcurrentHashMap<Int, Process>()
        private val syntheticPid = java.util.concurrent.atomic.AtomicInteger(1000)
    }
}