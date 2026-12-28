package com.wizard.wmb.linux.qemu

import java.io.File

/** Phase 0 探针所需文件路径；全部为绝对路径，参数构建不依赖 Android API。 */
data class Phase0Paths(
    val qemuExe: File,
    val kernel: File,
    val initramfs: File,
    val systemDisk: File,
    val dataDisk: File,
    val shareDir: File,
    val runDir: File,
    val logDir: File,
) {
    val qmpSocket: File get() = File(runDir, "qmp.sock")
    val agentSocket: File get() = File(runDir, "agent.sock")
    val serialLog: File get() = File(logDir, "serial.log")
    val qemuLog: File get() = File(logDir, "qemu.log")
}

/** 纯函数生成 QEMU 参数，便于 JVM 单测与后续替换为正式 QemuLauncher。 */
object QemuPhase0Args {
    const val KERNEL_CMDLINE = "console=ttyAMA0 rdinit=/init net.ifnames=0 mitigations=off arm64.nompam"

    fun build(
        paths: Phase0Paths,
        vcpu: Int = 2,
        memoryMb: Int = 2048,
        tbSizeMb: Int = 256,
    ): List<String> = buildList {
        add(paths.qemuExe.absolutePath)
        addAll(listOf("-machine", "virt"))
        addAll(listOf("-accel", "tcg,thread=multi,tb-size=$tbSizeMb"))
        addAll(listOf("-cpu", "max,pauth-impdef=on"))
        addAll(listOf("-smp", vcpu.toString()))
        addAll(listOf("-m", memoryMb.toString()))
        addAll(listOf("-kernel", paths.kernel.absolutePath))
        addAll(listOf("-initrd", paths.initramfs.absolutePath))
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
                "local,path=${paths.shareDir.absolutePath},mount_tag=hostshare,security_model=none,id=hostshare",
            ),
        )
        addAll(
            listOf(
                "-chardev", "socket,id=agent,path=${paths.agentSocket.absolutePath},server=on,wait=off",
                "-device", "virtio-serial-device",
                "-device", "virtserialport,chardev=agent,name=org.wizard.agent",
            ),
        )
        addAll(listOf("-device", "virtio-rng-device"))
        addAll(listOf("-device", "virtio-balloon-device"))
        addAll(listOf("-display", "none"))
        addAll(listOf("-serial", "file:${paths.serialLog.absolutePath}"))
        addAll(listOf("-qmp", "unix:${paths.qmpSocket.absolutePath},server=on,wait=off"))
    }
}
