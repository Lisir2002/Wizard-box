package com.wizard.wmb.linux.runtime

/** apk_tool 的路由决策：只读查询可走极速模式，修改系统盘与服务必须由虚拟机执行。 */
sealed interface ApkRouteDecision {
    data class Proot(val reason: String) : ApkRouteDecision
    data class Vm(val reason: String) : ApkRouteDecision
    data class Rejected(val message: String) : ApkRouteDecision
}

/**
 * 工具层的双引擎路由规则。
 *
 * 规则只描述「任务类别」而不是具体实现，方便单测覆盖；
 * 真正执行仍由 AgentToolHost 分别落到 LinuxEnv（proot-rs）或 QemuVmRuntime（Guest Agent）。
 */
object RuntimeToolRouting {
    private val apkMutation = Regex(
        """(?m)(^|[;&|()\n]\s*)apk(?:\s+--?[^\s;|&()]+(?:\s+\d+)?)*\s+(add|del|delete|upgrade|fix)\b""",
    )
    private val serviceControl = Regex(
        """(?m)(^|[;&|()\n]\s*)(rc-service|rc-update|openrc|systemctl|service)\b""",
    )
    private val initScript = Regex("""/etc/init\.d/[A-Za-z0-9._-]+""")
    private val daemonCommand = Regex(
        """(?m)(^|[;&|()\n]\s*)(mariadbd|mysqld|postgres|postgresql|nginx|redis-server|php-fpm[0-9]*|httpd|sshd|vsftpd|dockerd)\b""",
    )
    private val serviceBinaryCommand = Regex(
        """\b(mariadb|mysql|mariadb-admin|mysqladmin|mariadbd|mysqld|nginx|php-fpm[0-9]*|httpd|psql|pg_ctl|postgres)\b""",
    )

    private val mutatingApkVerbs = setOf("install", "update", "repair", "service")
    private val readOnlyApkVerbs = setOf("search", "info", "list")

    fun parseEngine(raw: String): EnginePreference = when (raw.trim().lowercase()) {
        "", "auto" -> EnginePreference.AUTO
        "proot", "proot-rs", "fast", "极速", "极速模式" -> EnginePreference.PROOT_RS
        "qemu", "qemu-vm", "vm", "虚拟机", "虚拟机模式" -> EnginePreference.QEMU_VM
        else -> EnginePreference.AUTO
    }

    /** 一条 shell 命令是否明确需要虚拟机（改系统盘或控制 OpenRC 服务）；普通命令保留在极速模式。 */
    fun shellRequiresVm(command: String): Boolean {
        if (command.isBlank()) return false
        return apkMutation.containsMatchIn(command) ||
            serviceControl.containsMatchIn(command) ||
            initScript.containsMatchIn(command)
    }

    /**
     * 虚拟机已就绪时，涉及虚拟机内服务和数据库客户端的命令优先在虚拟机内执行，
     * 避免装包/启动服务后 model 在极速模式里检查命令或连接 localhost 得到错误结论。
     */
    fun shellPrefersVmWhenReady(command: String): Boolean {
        if (command.isBlank()) return false
        return serviceBinaryCommand.containsMatchIn(command)
    }

    /** 后台任务是否应进入虚拟机：除系统级操作外，常驻守护进程也归虚拟机。 */
    fun jobRequiresVm(command: String): Boolean {
        if (command.isBlank()) return false
        return shellRequiresVm(command) || daemonCommand.containsMatchIn(command)
    }

    fun apkRoute(verb: String, preference: EnginePreference, qemuReady: Boolean): ApkRouteDecision {
        val clean = verb.trim().lowercase()
        val explicitVm = preference == EnginePreference.QEMU_VM
        val explicitProot = preference == EnginePreference.PROOT_RS
        return when (clean) {
            in mutatingApkVerbs -> when {
                explicitProot -> ApkRouteDecision.Rejected(
                    "动作「$clean」会修改持久系统盘或管理 OpenRC 服务，只能由虚拟机模式（qemu-vm）执行；请去掉 engine=proot-rs 或改为 engine=auto/qemu-vm。",
                )
                else -> ApkRouteDecision.Vm("动作 $clean 由虚拟机模式执行")
            }

            in readOnlyApkVerbs -> when {
                explicitVm -> ApkRouteDecision.Vm("调用方显式指定 qemu-vm")
                explicitProot -> ApkRouteDecision.Proot("调用方显式指定 proot-rs")
                qemuReady -> ApkRouteDecision.Vm("虚拟机已就绪，只读查询在虚拟机内核对安装状态")
                else -> ApkRouteDecision.Proot("极速模式快速只读查询，避免为查询启动虚拟机")
            }

            "check" -> when {
                explicitProot -> ApkRouteDecision.Proot("调用方显式在极速模式做环境快检")
                else -> ApkRouteDecision.Vm("环境快检由虚拟机模式核对软件包、命令与 OpenRC 服务")
            }

            else -> ApkRouteDecision.Proot("未知动作交由原有逻辑校验参数")
        }
    }
}

/** 工具结果末尾的统一引擎标识，模型与用户都能据此确认命令实际落在哪个引擎。 */
fun RuntimeEngine.engineFooter(): String = "\n[执行引擎：$id（$label）]"