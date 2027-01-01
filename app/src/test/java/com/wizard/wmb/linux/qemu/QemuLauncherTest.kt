package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.RuntimeConfig
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class QemuLauncherTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun paths(root: File, version: String? = null): VmPaths {
        val rootDir = File(root, "linux-vm")
        val images = File(rootDir, "images")
        if (version != null) {
            val dir = File(images, version).apply { mkdirs() }
            File(dir, "vmlinuz").writeText("kernel")
            File(dir, "initramfs.cpio").writeText("initrd")
            File(dir, "system.ext4").writeText("system")
            File(rootDir, "manifest.json").writeText(JSONObject().put("activeSystemVersion", version).toString())
        }
        return VmPaths(
            rootDir = rootDir,
            imagesDir = images,
            disksDir = File(rootDir, "disks"),
            backupsDir = File(rootDir, "backups"),
            runDir = File(rootDir, "run"),
            logsDir = File(rootDir, "logs"),
            systemDisk = File(File(rootDir, "disks"), "system.ext4"),
            dataDisk = File(File(rootDir, "disks"), "data.ext4"),
        )
    }

    @Test
    fun `buildSpec selects active image version and required qemu devices`() {
        val root = tmp.newFolder("vm")
        val vmPaths = paths(root, version = "phase1-0")
        val launcher = AndroidQemuLauncher(File(root, "native"), File(root, "home"), File(root, "tmp"))
        val share = File(root, "share").apply { mkdirs() }
        val config = RuntimeConfig(vcpu = 3, memoryMb = 1536, workspaceMode = WorkspaceShareMode.LOCAL, tbSizeMb = 384)
        val spec = launcher.buildSpec(config, vmPaths, emptyList(), share)
        val argv = spec.argv

        assertEquals(File(root, "native/libqemu-system-aarch64.so").absolutePath, argv.first())
        assertTrue(argv.windowed(2, 1).any { it[0] == "-kernel" && it[1] == File(vmPaths.imagesDir, "phase1-0/vmlinuz").absolutePath })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-initrd" && it[1] == File(vmPaths.imagesDir, "phase1-0/initramfs.cpio").absolutePath })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-smp" && it[1] == "3" })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-m" && it[1] == "1536" })
        assertTrue(argv.any { it == "tcg,thread=multi,tb-size=384" })
        assertTrue(argv.contains("max,pauth-impdef=on"))
        assertTrue(argv.contains("console=ttyAMA0 rdinit=/init quiet loglevel=3 net.ifnames=0 mitigations=off arm64.nompam"))
        assertTrue(argv.any { it.contains("id=sys") && it.contains(vmPaths.systemDisk.absolutePath) })
        assertTrue(argv.any { it.contains("id=data") && it.contains(vmPaths.dataDisk.absolutePath) })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-virtfs" && it[1].contains("path=${share.absolutePath}") && it[1].contains("mount_tag=hostshare") })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-chardev" && it[1].contains(vmPaths.agentSocket.absolutePath) })
        assertTrue(argv.contains("virtserialport,chardev=agent,name=org.wizard.agent"))
        assertTrue(argv.windowed(2, 1).any { it[0] == "-qmp" && it[1] == "unix:${vmPaths.qmpSocket.absolutePath},server=on,wait=off" })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-serial" && it[1] == "file:${vmPaths.serialLog.absolutePath}" })
        assertTrue(argv.contains("-display") && argv.contains("none"))
        assertEquals(vmPaths.qemuLog, spec.qemuLog)
        assertEquals(File(root, "native").absolutePath, spec.env["LD_LIBRARY_PATH"])
        assertEquals(vmPaths.runDir, spec.workingDir)
    }

    @Test
    fun `buildSpec falls back to unified rootfs version and clamps minimum resources`() {
        val root = tmp.newFolder("vm2")
        val vmPaths = paths(root)
        val launcher = AndroidQemuLauncher(File(root, "native"), File(root, "home"), File(root, "tmp"))
        val config = RuntimeConfig(vcpu = 0, memoryMb = 64, dataDiskSizeBytes = 0, workspaceMode = WorkspaceShareMode.SHARED)
        val argv = launcher.buildSpec(config, vmPaths, emptyList(), File(root, "share")).argv
        assertTrue(argv.windowed(2, 1).any { it[0] == "-kernel" && it[1].endsWith("images/rootfs/vmlinuz") })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-smp" && it[1] == "1" })
        assertTrue(argv.windowed(2, 1).any { it[0] == "-m" && it[1] == "256" })
        assertTrue(argv.any { it == "tcg,thread=multi,tb-size=256" })
    }

    @Test
    fun `stream inbox delivers buffered data then end and closes`() = runBlocking {
        val inbox = WagStreamInbox()
        inbox.offer(WagStreamFrame.Data(byteArrayOf(1, 2)))
        inbox.offer(WagStreamFrame.Data(byteArrayOf(3)))
        inbox.offer(WagStreamFrame.End)
        val frames = inbox.frames.toList()
        assertEquals(3, frames.size)
        assertTrue(frames[0] is WagStreamFrame.Data && (frames[0] as WagStreamFrame.Data).bytes.contentEquals(byteArrayOf(1, 2)))
        assertTrue(frames[1] is WagStreamFrame.Data && (frames[1] as WagStreamFrame.Data).bytes.contentEquals(byteArrayOf(3)))
        assertEquals(WagStreamFrame.End, frames[2])
    }

    @Test
    fun `stream inbox reports tail dropped bytes when a full stream ends`() = runBlocking {
        val inbox = WagStreamInbox(8)
        repeat(8) { i ->
            inbox.offer(WagStreamFrame.Data(byteArrayOf(1), seq = i.toLong()))
        }
        inbox.offer(WagStreamFrame.Data(byteArrayOf(2, 3, 4), seq = 8))
        inbox.offer(WagStreamFrame.End)
        val received = mutableListOf<WagStreamFrame>()
        var tailGap = 0L
        try {
            inbox.frames.collect { received += it }
        } catch (gap: WagStreamTailGap) {
            tailGap = gap.bytes
        }
        assertEquals(8, received.size)
        assertEquals(3L, tailGap)
        assertEquals(1L, inbox.droppedFrames)
        assertEquals(3L, inbox.droppedBytes)
    }


    @Test
    fun `android 7 launch env preloads shim only on api 24 and 25`() {
        val bin = tmp.newFolder("bin")
        val shim = File(bin, "libwmb_android7shim.so").apply { writeText("stub") }
        val base = mapOf("LD_LIBRARY_PATH" to bin.absolutePath)
        val api25 = withAndroid7QemuShimEnv(bin, base, 25)
        assertEquals(shim.absolutePath, api25["LD_PRELOAD"])
        assertEquals(shim.absolutePath, withAndroid7QemuShimEnv(bin, base, 24)["LD_PRELOAD"])
        assertEquals(base, withAndroid7QemuShimEnv(bin, base, 26))
        val existing = base + ("LD_PRELOAD" to "/tmp/old.so")
        assertEquals(shim.absolutePath + ":/tmp/old.so", withAndroid7QemuShimEnv(bin, existing, 24)["LD_PRELOAD"])
    }

    @Test
    fun `start appends merged stdout and stderr to qemu log`() = runBlocking {
        val root = tmp.newFolder("qemu-run")
        val launcher = AndroidQemuLauncher(File(root, "native"), File(root, "home"), File(root, "tmp"))
        val log = File(root, "qemu.log").apply {
            parentFile?.mkdirs()
            writeText("old-line\n")
        }
        val spec = QemuLaunchSpec(
            executable = File("/bin/sh"),
            argv = listOf("/bin/sh", "-c", "echo hello-qemu; echo err-line >&2"),
            env = emptyMap(),
            qmpSocket = File(root, "qmp.sock"),
            agentSocket = File(root, "agent.sock"),
            serialLog = File(root, "serial.log"),
            workingDir = File(root, "work").apply { mkdirs() },
            qemuLog = log,
        )
        val process = launcher.start(spec)
        val code = withTimeout(5_000L) { process.exitCodeFlow.filterNotNull().first() }
        assertEquals(0, code)
        val text = log.readText()
        assertTrue(text.contains("old-line"))
        assertTrue(text.contains("hello-qemu"))
        assertTrue(text.contains("err-line"))
    }

    @Test
    fun `stop terminates a long running child process`() = runBlocking {
        val root = tmp.newFolder("qemu-stop")
        val launcher = AndroidQemuLauncher(File(root, "native"), File(root, "home"), File(root, "tmp"))
        val spec = QemuLaunchSpec(
            executable = File("/bin/sleep"),
            argv = listOf("/bin/sleep", "30"),
            env = emptyMap(),
            qmpSocket = File(root, "qmp.sock"),
            agentSocket = File(root, "agent.sock"),
            serialLog = File(root, "serial.log"),
            workingDir = File(root, "work").apply { mkdirs() },
            qemuLog = File(root, "qemu.log"),
        )
        val process = launcher.start(spec)
        delay(100L)
        launcher.stop(process, graceful = false, timeoutMs = 500L)
        val code = withTimeout(5_000L) { process.exitCodeFlow.filterNotNull().first() }
        assertTrue(code != 0)
    }

    @Test
    fun `vm pid parsing and cmdline guard only accept qemu processes`() {
        assertEquals(4321, parseVmPid("4321\n"))
        assertEquals(4321, parseVmPid("  4321  "))
        assertEquals(null, parseVmPid(""))
        assertEquals(null, parseVmPid("not-a-pid"))
        assertEquals(null, parseVmPid("0"))
        assertEquals(null, parseVmPid("-12"))

        assertTrue(looksLikeQemuCmdline("/data/app/bin/libqemu-system-aarch64.so -machine virt"))
        assertTrue(looksLikeQemuCmdline("/usr/bin/qemu-system-aarch64 -machine virt"))
        assertFalse(looksLikeQemuCmdline("/system/bin/sh -c echo"))
        assertFalse(looksLikeQemuCmdline(""))
    }

    @Test
    fun `port risk advisor flags database and admin ports`() {
        assertTrue(PortRiskAdvisor.isSensitiveServicePort(3306))
        assertTrue(PortRiskAdvisor.isSensitiveServicePort(5432))
        assertTrue(PortRiskAdvisor.isSensitiveServicePort(6379))
        assertTrue(PortRiskAdvisor.isSensitiveServicePort(22))
        assertFalse(PortRiskAdvisor.isSensitiveServicePort(8080))
        assertFalse(PortRiskAdvisor.isSensitiveServicePort(443))
        assertTrue(PortRiskAdvisor.warningFor(3306)?.contains("数据库") == true)
        assertEquals(null, PortRiskAdvisor.warningFor(8080))
    }
}
