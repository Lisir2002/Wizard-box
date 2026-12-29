package com.wizard.wmb.core.agent

/**
 * QEMU 虚拟机内 OpenRC 服务（当前为 MariaDB）初始化与就绪检查脚本的纯逻辑拼装与结果解析。
 *
 * 抽成不依赖宿主运行时的 internal 纯函数，便于单元测试覆盖：成功、跳过、初始化失败、
 * 初始化后系统表目录缺失、半残留清理、健康检查命令优先级等场景。
 */
internal object VmServiceScripts {

    const val INIT_LOG = "/tmp/wmb-mariadb-init.log"

    /** 初始化结果：退出码与输出标记双重判断，不能只靠 grep 标记。 */
    sealed class MariadbInitOutcome {
        /** 本次新初始化成功 */
        data object Ok : MariadbInitOutcome()

        /** 已存在有效系统表目录，跳过初始化 */
        data object Skipped : MariadbInitOutcome()

        /** 初始化失败：[exitCode] 为安装器退出码（缺失工具 13、系统表目录未生成 14），[detail] 为日志尾部关键片段 */
        data class Failed(val exitCode: Int, val detail: String) : MariadbInitOutcome()
    }

    /**
     * MariaDB 数据目录初始化脚本（在 QEMU 虚拟机内以 root 执行）：
     * - 已存在有效 /var/lib/mysql/mysql 系统表目录则跳过；
     * - 半初始化残留（数据目录非空但无 mysql 系统表目录）只清理 /var/lib/mysql 内残留文件后再初始化；
     * - 显式捕获安装器退出码，失败时输出 __INIT_FAILED__ 与日志尾部；
     * - 初始化后必须确认系统表目录生成，否则视为失败，不继续启动服务。
     */
    fun buildMariadbInitScript(): String {
        val script = """
            set -u
            INIT_LOG=§INIT_LOG§
            mkdir -p /run/mysqld /var/lib/mysql /tmp /var/tmp
            # rootfs 1.3.3 缺省 /tmp、/var/tmp 为 0755；mariadb-install-db 降权到 mysql 后
            # 需要在 /var/tmp 创建 ibXXXXXX 临时文件，目录不可写会直接 Errno 13 permission denied
            chmod 1777 /tmp /var/tmp 2>/dev/null || true
            chown -R mysql:mysql /run/mysqld /var/lib/mysql 2>/dev/null || true
            chmod 755 /run/mysqld 2>/dev/null || true

            # 已存在有效系统表目录：幂等跳过
            if [ -d /var/lib/mysql/mysql ]; then
              echo __INIT_SKIPPED__
              exit 0
            fi

            # 半初始化残留：数据目录非空但无 mysql 系统表目录，只清理 /var/lib/mysql 内残留文件
            if [ -n "§(ls -A /var/lib/mysql 2>/dev/null)" ]; then
              rm -rf /var/lib/mysql/* /var/lib/mysql/.[!.]* 2>/dev/null || true
            fi

            MINSTALL=§(command -v mariadb-install-db || command -v mysql_install_db || true)
            if [ -z "§MINSTALL" ]; then
              echo __INIT_FAILED__
              echo "INIT_TOOL_MISSING: mariadb-install-db / mysql_install_db 均不存在"
              exit 13
            fi

            "§MINSTALL" --user=mysql --datadir=/var/lib/mysql --skip-test-db > "§INIT_LOG§" 2>&1
            RC=§?
            if [ "§RC" != "0" ]; then
              echo __INIT_FAILED__
              echo "INIT_EXIT=§RC"
              echo "INIT_DIAG: §(ls -ld /var /var/tmp /var/lib/mysql 2>&1 | tr '\n' ';')"
              tail -n 40 "§INIT_LOG§" 2>/dev/null || true
              exit "§RC"
            fi

            # 初始化后必须确认系统表目录生成
            if [ ! -d /var/lib/mysql/mysql ]; then
              echo __INIT_FAILED__
              echo "INIT_DIR_MISSING: /var/lib/mysql/mysql 系统表目录未生成"
              tail -n 40 "§INIT_LOG§" 2>/dev/null || true
              exit 14
            fi

            chown -R mysql:mysql /var/lib/mysql 2>/dev/null || true
            echo __INIT_OK__
        """.trimIndent()
        return script
            .replace("§INIT_LOG§", INIT_LOG)
            .replace('§', '$')
    }

    /**
     * 解析初始化脚本结果：退出码为 0 且输出带 __INIT_OK__ / __INIT_SKIPPED__ 标记才算成功；
     * 其余（退出码非 0，或退出码 0 但缺少成功标记）一律视为失败。
     */
    fun parseMariadbInitResult(exitCode: Int, output: String): MariadbInitOutcome {
        val okMarkers = listOf("__INIT_OK__", "__INIT_SKIPPED__")
        val successMarker = okMarkers.firstOrNull { output.contains(it) }
        if (exitCode == 0 && successMarker != null) {
            return if (successMarker == "__INIT_SKIPPED__") MariadbInitOutcome.Skipped else MariadbInitOutcome.Ok
        }
        val detail = output.lineSequence()
            .filter { !it.trimStart().startsWith("__INIT_") }
            .joinToString("\n")
            .trim()
            .ifBlank { "（无初始化日志输出）" }
        return MariadbInitOutcome.Failed(exitCode, detail.take(1_500))
    }

    /**
     * 健康检查脚本：优先 mariadb-admin，仅当 mariadb-admin 不存在时才回退 mysqladmin；
     * 轮询 [attempts] 次，每次间隔 1 秒。
     */
    fun buildMariadbReadyScript(attempts: Int = 30): String {
        val n = attempts.coerceIn(1, 120)
        val script = """
            i=0
            while [ §i -lt §N ]; do
              if command -v mariadb-admin >/dev/null 2>&1; then
                if mariadb-admin -uroot --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then echo READY; exit 0; fi
              elif command -v mysqladmin >/dev/null 2>&1; then
                if mysqladmin -uroot --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then echo READY; exit 0; fi
              fi
              i=§((i+1))
              sleep 1
            done
            echo NOT_READY
            exit 1
        """.trimIndent()
        return script.replace("§N", n.toString()).replace('§', '$')
    }
}
