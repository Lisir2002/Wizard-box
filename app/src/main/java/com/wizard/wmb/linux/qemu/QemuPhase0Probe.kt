package com.wizard.wmb.linux.qemu

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface QemuPhase0State {
    data object Idle : QemuPhase0State
    data class Running(val stage: String, val detail: String? = null) : QemuPhase0State
    data class Success(val report: QemuPhase0Report) : QemuPhase0State
    data class Failed(val stage: String, val message: String, val logTail: String) : QemuPhase0State
}

data class QemuPhase0Report(
    val bootMs: Long,
    val qmpOk: Boolean,
    val hostMountOk: Boolean,
    val dataMountOk: Boolean,
    val shareMarkOk: Boolean,
    val hostfwdPort: Int,
    val httpOk: Boolean,
    val agentHelloMs: Long,
    val agentExecMs: Long,
    val agentKernel: String,
    val sharePath: String,
    val reportFile: String,
)

/**
 * QEMU Phase 0 真机探针：只验证系统层最短启动链路。
 *
 * 流程：释放内置最小内核/initramfs/磁盘 → 启动 QEMU TCG → 串口 READY → QMP 动态 hostfwd →
 * 访问 guest HTTP → virtio-serial WAG1 握手与 exec.run → 优雅退出并写报告。
 * 不包含 GPU、看屏、ADB 桥与正式镜像管理。
 */
object QemuPhase0Probe {
    private const val TAG = "QemuPhase0Probe"
    private const val ASSET_VERSION = "phase0-2"
    private const val BOOT_TIMEOUT_MS = 90_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)
    private val requestSeq = AtomicInteger(1)
    private val _state = MutableStateFlow<QemuPhase0State>(QemuPhase0State.Idle)
    val state: StateFlow<QemuPhase0State> = _state.asStateFlow()

    fun start(context: Context) {
        if (!busy.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            try {
                _state.value = QemuPhase0State.Running("准备探针资产")
                val result = runProbe(app) { stage, detail ->
                    _state.value = QemuPhase0State.Running(stage, detail)
                }
                _state.value = QemuPhase0State.Success(result)
            } catch (t: Throwable) {
                Log.w(TAG, "Phase 0 probe failed", t)
                val logTail = readLogTail(app).ifBlank { t.stackTraceToString().takeLast(2000) }
                _state.value = QemuPhase0State.Failed(
                    stage = (_state.value as? QemuPhase0State.Running)?.stage ?: "运行探针",
                    message = t.message ?: t.javaClass.simpleName,
                    logTail = logTail,
                )
            } finally {
                busy.set(false)
            }
        }
    }

    private fun runProbe(context: Context, progress: (String, String?) -> Unit): QemuPhase0Report {
        val qemuExe = File(context.applicationInfo.nativeLibraryDir, "libqemu-system-aarch64.so")
        if (!qemuExe.isFile) {
            throw IllegalStateException("APK 未内置 libqemu-system-aarch64.so（当前为 Phase 0 测试包专用资产）")
        }
        if (!qemuExe.canExecute()) {
            throw IllegalStateException("QEMU 可执行文件没有执行权限：${qemuExe.absolutePath}")
        }

        val base = File(context.filesDir, "linux-vm/phase0")
        val images = File(base, "images")
        val disks = File(base, "disks")
        val run = File(base, "run")
        val logs = File(base, "logs")
        listOf(images, disks, run, logs).forEach { it.mkdirs() }

        val assetRoot = "qemu/phase0"
        val kernel = File(images, "vmlinuz")
        val initramfs = File(images, "initramfs.cpio")
        val systemDisk = File(disks, "system.ext4")
        val dataDisk = File(disks, "data.ext4")
        val marker = File(base, "assets.version")
        if (marker.readTextOrNull() != ASSET_VERSION || !kernel.isFile || !initramfs.isFile ||
            !systemDisk.isFile || !dataDisk.isFile
        ) {
            progress("释放 Phase 0 资产", "内核 / initramfs / ext4 镜像")
            copyAsset(context, "$assetRoot/vmlinuz", kernel)
            copyAsset(context, "$assetRoot/initramfs.cpio", initramfs)
            copyAsset(context, "$assetRoot/system.ext4", systemDisk)
            copyAsset(context, "$assetRoot/data.ext4", dataDisk)
            marker.writeText(ASSET_VERSION)
        }

        val shareDir = (context.getExternalFilesDir(null)?.let { File(it, "WizardMagicBox/workspace") }
            ?: File(context.filesDir, "WizardMagicBox/workspace")).also { it.mkdirs() }
        File(shareDir, "phase0-share.txt").writeText("wizard phase0 shared workspace\n")

        File(run, "qmp.sock").delete()
        File(run, "agent.sock").delete()
        File(logs, "serial.log").delete()
        File(logs, "qemu.log").delete()

        val paths = Phase0Paths(
            qemuExe = qemuExe,
            kernel = kernel,
            initramfs = initramfs,
            systemDisk = systemDisk,
            dataDisk = dataDisk,
            shareDir = shareDir,
            runDir = run,
            logDir = logs,
        )
        val argv = QemuPhase0Args.build(paths)
        Log.i(TAG, "launch: " + argv.joinToString(" "))
        val pb = ProcessBuilder(argv)
            .directory(run)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(paths.qemuLog))
        pb.environment()["HOME"] = context.filesDir.absolutePath
        pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
        pb.environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
        val startedAt = System.currentTimeMillis()
        val process = pb.start()
        progress("等待内核与 Guest Agent 启动", "serial.log · 超时 ${BOOT_TIMEOUT_MS / 1000}s")

        var qmpSession: QmpSession? = null
        var agentSession: AgentSession? = null
        try {
            val readyLine = waitForSerialReady(process, paths.serialLog, BOOT_TIMEOUT_MS)
            val bootMs = System.currentTimeMillis() - startedAt
            val hostMountOk = readyLine.contains("host_mount=ok")
            val dataMountOk = readyLine.contains("data_mount=ok")
            val shareMarkOk = readyLine.contains("share_mark=ok")
            if (!hostMountOk || !dataMountOk || !shareMarkOk) {
                throw IllegalStateException("guest 挂载检查失败：$readyLine")
            }

            progress("验证 QMP 与端口转发", null)
            qmpSession = QmpSession.connect(paths.qmpSocket)
            val status = qmpSession.command("query-status")
            if (!status.optBoolean("running", false)) {
                throw IllegalStateException("QMP query-status 未处于 running：$status")
            }
            val hostPort = freeLoopbackPort()
            val addResult = qmpSession.hmp("hostfwd_add net0 tcp:127.0.0.1:$hostPort-:8080")
            if (addResult.contains("failed", ignoreCase = true) || addResult.contains("error", ignoreCase = true)) {
                throw IllegalStateException("QMP hostfwd_add 失败：$addResult")
            }
            waitForHttp(hostPort, 12_000L)
            val httpJson = getJson(hostPort)
            val httpOk = httpJson.optBoolean("workspaceMounted", false) && httpJson.optBoolean("dataMounted", false)
            if (!httpOk) throw IllegalStateException("guest HTTP 状态异常：$httpJson")
            qmpSession.hmp("hostfwd_remove net0 tcp:127.0.0.1:$hostPort")

            progress("验证 virtio-serial Guest Agent", null)
            agentSession = AgentSession.connect(paths.agentSocket)
            val helloStart = System.currentTimeMillis()
            val hello = agentSession.hello()
            val helloMs = System.currentTimeMillis() - helloStart
            if (!hello.optBoolean("workspaceMounted", false) || !hello.optBoolean("dataMounted", false)) {
                throw IllegalStateException("agent HELLO 挂载状态异常：$hello")
            }
            val pong = agentSession.ping("phase0-ping")
            if (pong != "phase0-ping") throw IllegalStateException("agent PING/PONG 不一致：$pong")

            val execStart = System.currentTimeMillis()
            // Android 的 JSONObject.put(String, Object) 不会像参考版 org.json 那样自动包装 Collection；
            // 直接放 Kotlin List 会被序列化成字符串，Guest 端解析 argv 就会失败。必须显式构造 JSONArray。
            val execParams = JSONObject()
                .put("argv", JSONArray().put("/bin/uname").put("-a"))
                .put("timeoutMs", 8000)
            val exec = agentSession.request("exec.run", execParams)
            val execMs = System.currentTimeMillis() - execStart
            if (!exec.optBoolean("ok", false)) throw IllegalStateException("agent exec.run 失败：$exec")
            val kernelText = exec.optJSONObject("result")?.optString("stdout")?.trim().orEmpty()

            qmpSession.command("balloon", JSONObject().put("value", 1536L * 1024 * 1024))
            val pidAlive = process.isAlive
            if (!pidAlive) throw IllegalStateException("QEMU 进程已提前退出")

            val report = QemuPhase0Report(
                bootMs = bootMs,
                qmpOk = true,
                hostMountOk = hostMountOk,
                dataMountOk = dataMountOk,
                shareMarkOk = shareMarkOk,
                hostfwdPort = hostPort,
                httpOk = httpOk,
                agentHelloMs = helloMs,
                agentExecMs = execMs,
                agentKernel = kernelText,
                sharePath = shareDir.absolutePath,
                reportFile = File(base, "report.json").absolutePath,
            )
            File(base, "report.json").writeText(report.toJson().toString(2))
            return report
        } finally {
            try {
                agentSession?.close()
            } catch (_: Throwable) {
            }
            try {
                qmpSession?.quit()
            } catch (_: Throwable) {
            }
            try {
                qmpSession?.close()
            } catch (_: Throwable) {
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }

    private fun waitForSerialReady(process: Process, serial: File, timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var tail = ""
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) {
                throw IllegalStateException("QEMU 在启动阶段退出（exit=${process.exitValue()}），请查看 qemu.log / serial.log")
            }
            val text = serial.readTextOrNull().orEmpty()
            if (text.isNotBlank()) tail = text.takeLast(800)
            text.lineSequence().lastOrNull { it.startsWith("WMB_PHASE0_READY") }?.let { return it }
            Thread.sleep(200)
        }
        throw IllegalStateException("等待 guest READY 超时（${timeoutMs / 1000}s）：$tail")
    }

    private fun waitForHttp(port: Int, timeoutMs: Long): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                return getJson(port)
            } catch (t: Throwable) {
                lastError = t
                Thread.sleep(250)
            }
        }
        throw IllegalStateException("hostfwd 后访问 guest HTTP 失败：${lastError?.message}")
    }

    private fun getJson(port: Int): JSONObject {
        // 用原始 TCP 发 HTTP/1.0 请求，避免 targetSdk 35 默认禁止明文 HTTP 的策略影响本地探针
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 2000)
            socket.soTimeout = 2500
            val out = socket.getOutputStream()
            out.write("GET /phase0 HTTP/1.0\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val raw = socket.getInputStream().bufferedReader().use { it.readText() }
            val split = raw.indexOf("\r\n\r\n")
            if (split < 0) throw IllegalStateException("invalid HTTP response")
            val head = raw.substring(0, split)
            if (!head.lineSequence().first().contains(" 200 ")) {
                throw IllegalStateException("HTTP status: ${head.lineSequence().first()}")
            }
            return JSONObject(raw.substring(split + 4))
        }
    }

    private fun freeLoopbackPort(): Int = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
        it.localPort
    }

    private fun copyAsset(context: Context, assetPath: String, dest: File) {
        dest.parentFile?.mkdirs()
        context.assets.open(assetPath).use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun readLogTail(context: Context): String {
        val base = File(context.filesDir, "linux-vm/phase0/logs")
        val serial = File(base, "serial.log").readTextOrNull().orEmpty().takeLast(1600)
        val qemu = File(base, "qemu.log").readTextOrNull().orEmpty().takeLast(1600)
        return buildString {
            if (serial.isNotBlank()) appendLine("[serial]").appendLine(serial)
            if (qemu.isNotBlank()) appendLine("[qemu]").appendLine(qemu)
        }.trim()
    }

    private fun File.readTextOrNull(): String? = try {
        if (isFile) readText() else null
    } catch (_: Throwable) {
        null
    }

    private fun QemuPhase0Report.toJson(): JSONObject = JSONObject().apply {
        put("bootMs", bootMs)
        put("qmpOk", qmpOk)
        put("hostMountOk", hostMountOk)
        put("dataMountOk", dataMountOk)
        put("shareMarkOk", shareMarkOk)
        put("hostfwdPort", hostfwdPort)
        put("httpOk", httpOk)
        put("agentHelloMs", agentHelloMs)
        put("agentExecMs", agentExecMs)
        put("agentKernel", agentKernel)
        put("sharePath", sharePath)
        put("reportFile", reportFile)
    }

    private class QmpSession(private val socket: LocalSocket) : AutoCloseable {
        private val reader = BufferedReader(InputStreamReader(socket.inputStream))
        private val output = socket.outputStream
        private val greeting: JSONObject = JSONObject(reader.readLine())

        init {
            command("qmp_capabilities", null)
        }

        fun execute(execute: String, arguments: JSONObject? = JSONObject()): Any? {
            val req = JSONObject().put("execute", execute)
            if (arguments != null) req.put("arguments", arguments)
            output.write((req.toString() + "\n").toByteArray())
            output.flush()
            while (true) {
                val line = reader.readLine() ?: throw IllegalStateException("QMP 连接已关闭")
                val obj = JSONObject(line)
                if (obj.has("event")) continue
                if (obj.has("error")) throw IllegalStateException("QMP $execute 失败：${obj.get("error")}")
                return obj.opt("return")
            }
        }

        fun command(execute: String, arguments: JSONObject? = JSONObject()): JSONObject {
            val ret = execute(execute, arguments)
            return ret as? JSONObject ?: JSONObject().put("value", ret)
        }

        fun hmp(line: String): String =
            execute("human-monitor-command", JSONObject().put("command-line", line)).toString()

        fun quit() {
            command("quit", null)
        }

        override fun close() {
            try {
                reader.close()
            } catch (_: Throwable) {
            }
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }

        companion object {
            fun connect(path: File, timeoutMs: Long = 10_000L): QmpSession {
                val deadline = System.currentTimeMillis() + timeoutMs
                var last: Throwable? = null
                while (System.currentTimeMillis() < deadline) {
                    val socket = LocalSocket()
                    try {
                        socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                        return QmpSession(socket)
                    } catch (t: Throwable) {
                        last = t
                        try {
                            socket.close()
                        } catch (_: Throwable) {
                        }
                        Thread.sleep(200)
                    }
                }
                throw IllegalStateException("连接 QMP socket 失败：${last?.message}")
            }
        }
    }

    private class AgentSession(private val socket: LocalSocket) : AutoCloseable {
        private val input = DataInputStream(socket.inputStream)
        private val output = socket.outputStream

        fun hello(): JSONObject {
            val reqId = requestSeq.getAndIncrement()
            send(WagProtocol.TYPE_HELLO, reqId, JSONObject().put("protocol", 1).put("clientVersion", "phase0").toString().toByteArray())
            val (type, rid, payload) = readFrame()
            if (type != WagProtocol.TYPE_HELLO_ACK || rid != reqId) {
                throw IllegalStateException("HELLO_ACK 不匹配：type=$type rid=$rid")
            }
            return JSONObject(String(payload, Charsets.UTF_8))
        }

        fun ping(payload: String): String {
            val reqId = requestSeq.getAndIncrement()
            send(WagProtocol.TYPE_PING, reqId, payload.toByteArray())
            val (type, rid, data) = readFrame()
            if (type != WagProtocol.TYPE_PONG || rid != reqId) {
                throw IllegalStateException("PONG 不匹配：type=$type rid=$rid")
            }
            return String(data, Charsets.UTF_8)
        }

        fun request(method: String, params: JSONObject): JSONObject {
            val reqId = requestSeq.getAndIncrement()
            val body = JSONObject().put("method", method).put("params", params).toString().toByteArray()
            send(WagProtocol.TYPE_REQUEST, reqId, body)
            val (type, rid, data) = readFrame()
            if (type != WagProtocol.TYPE_RESPONSE || rid != reqId) {
                throw IllegalStateException("RESPONSE 不匹配：type=$type rid=$rid")
            }
            return JSONObject(String(data, Charsets.UTF_8))
        }

        private fun send(type: Int, requestId: Int, payload: ByteArray) {
            val frame = WagProtocol.encode(WagFrameHeader(type = type, requestId = requestId, payloadLength = payload.size), payload)
            output.write(frame)
            output.flush()
        }

        private fun readFrame(): Triple<Int, Int, ByteArray> {
            val headerBytes = ByteArray(WagProtocol.HEADER_BYTES)
            input.readFully(headerBytes)
            val header = WagProtocol.decodeHeader(headerBytes)
            val payload = ByteArray(header.payloadLength)
            input.readFully(payload)
            return Triple(header.type, header.requestId, payload)
        }

        override fun close() {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }

        companion object {
            fun connect(path: File, timeoutMs: Long = 10_000L): AgentSession {
                val deadline = System.currentTimeMillis() + timeoutMs
                var last: Throwable? = null
                while (System.currentTimeMillis() < deadline) {
                    val socket = LocalSocket()
                    try {
                        socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                        return AgentSession(socket)
                    } catch (t: Throwable) {
                        last = t
                        try {
                            socket.close()
                        } catch (_: Throwable) {
                        }
                        Thread.sleep(200)
                    }
                }
                throw IllegalStateException("连接 Guest Agent socket 失败：${last?.message}")
            }
        }
    }
}
