package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.WorkspaceStore

/**
 * QEMU 单虚拟机多工作区的进程级隔离。
 *
 * 9p 把整个 `workspace-root` 导出到 guest 的 `/mnt/host`，默认工作区还会被 init
 * 绑到全局 `/root`。如果每条命令直接在 guest 初始 mount namespace 执行，模型在
 * 新工作区里仍能通过 `/root`、`/mnt/host/workspaces/<id>` 读到默认工作区和其他项目。
 *
 * 这里把每条 exec / PTY 命令包进独立的 mount namespace：
 * 1. `unshare --mount` 创建私有挂载命名空间；
 * 2. 把当前工作区的 9p 源目录 bind 到本命名空间的 `/root`；
 * 3. 懒卸载 `/mnt/host`（失败则用空 tmpfs 盖住），隐藏其他工作区；
 * 4. 切到目标 cwd 后原样执行命令。
 *
 * 这样所有沿用 `/root` 约定的工具、提示词、临时目录、技能与检查点天然落到当前工作区，
 * 对其他工作区的普通路径访问会被挡住。注意这是功能隔离：guest 内进程都是 root，
 * 不能作为对抗恶意 root 进程的安全沙箱。
 */
internal object WorkspaceIsolation {

    const val DEFAULT_EXPORT_SOURCE = "/mnt/host/workspace"
    const val WORKSPACES_EXPORT_PREFIX = "/mnt/host/workspaces/"

    /** 当前工作区在 guest 9p 共享根下的物理源路径（隐藏 /mnt/host 之前使用） */
    fun exportSource(workspaceId: String, defaultId: String = "default"): String {
        val raw = workspaceId.trim().ifBlank { defaultId }
        return if (raw == defaultId) DEFAULT_EXPORT_SOURCE
        else WORKSPACES_EXPORT_PREFIX + WorkspaceStore.safeId(raw)
    }

    /** 隔离命名空间内的工作目录：相对路径相对当前工作区 `/root` */
    fun resolveTargetCwd(cwd: String?): String {
        var raw = cwd?.trim().orEmpty()
        if (raw.isEmpty()) return "/root"
        if (raw.startsWith("/")) return raw
        while (raw.startsWith("./")) raw = raw.substring(2)
        raw = raw.trimStart('/')
        return if (raw.isEmpty()) "/root" else "/root/" + raw
    }

    /** 把原始 argv 包装成 mount namespace 隔离启动命令；原命令参数不经过 shell 二次拼接 */
    fun wrap(command: List<String>, exportSource: String, cwd: String?): List<String> {
        require(command.isNotEmpty()) { "command 不能为空" }
        require(exportSource == DEFAULT_EXPORT_SOURCE || exportSource.startsWith(WORKSPACES_EXPORT_PREFIX)) {
            "非法的工作区导出路径：$exportSource"
        }
        val targetCwd = resolveTargetCwd(cwd)
        return listOf(
            "/usr/bin/unshare",
            "--mount",
            "--propagation",
            "private",
            "/bin/bash",
            "-c",
            WRAPPER_SCRIPT,
            "wmb-workspace",
            exportSource,
            targetCwd,
        ) + command
    }

    /**
     * `bash -c` 之后的参数：$0=wmb-workspace，$1=工作区源路径，$2=目标 cwd，$3..=原始 argv。
     * 脚本只用 rootfs 内已确认存在的 `/bin/mount`、`/bin/umount`、`/usr/bin/unshare`。
     */
    internal val WRAPPER_SCRIPT: String = """
        set -u
        export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
        /bin/mount --bind "${'$'}1" /root || {
          echo "WMB_WORKSPACE_ISOLATION_FAIL: 挂载工作区 ${'$'}1 到 /root 失败" >&2
          exit 97
        }
        if ! /bin/umount -l /mnt/host 2>/dev/null; then
          /bin/mount -t tmpfs -o mode=0755,size=1m tmpfs /mnt/host || {
            echo "WMB_WORKSPACE_ISOLATION_FAIL: 隐藏 /mnt/host 失败" >&2
            exit 98
          }
        fi
        cd "${'$'}2" || {
          echo "WMB_WORKSPACE_CWD_FAIL: 进入目录 ${'$'}2 失败" >&2
          exit 99
        }
        shift 2
        exec "${'$'}@"
    """.trimIndent()
}