package com.wizard.wmb.core.agent

/**
 * 容器内直接初始化并启动系统服务的规格生成器（精简 Alpine 容器无运行中的 openrc/init，rc-service 不可靠）。
 *
 * 以 MariaDB/MySQL 为核心：
 * - 已运行则通过 ping 立即确认就绪，不重复拉起；
 * - 首次启动前确保 /run/mysqld 目录与属主就绪、/var/lib/mysql 数据目录已用 mariadb-install-db 初始化；
 * - 守护进程由宿主后台 job 会话拉起（保持常驻会话），随后宿主轮询 ping 直到真正可用或返回真实日志尾部。
 */
object ContainerServiceSpec {

    fun canonicalService(packages: String): String? {
        val tokens = packages.trim().lowercase().split(Regex("[\\s,，、]+")).filter { it.isNotEmpty() }
        val names = setOf("mariadb", "mariadb-server", "mysql", "mysql-server", "mysqld", "mariadbd")
        return if (tokens.any { it in names }) "mariadb" else null
    }

    /** 纯 POSIX sh 预检与初始化脚本；用 § 占位 $，避免 Kotlin 字符串模板误解析 */
    fun buildMariaPrecheckScript(): String {
        val script = """
            if ! apk info -e mariadb >/dev/null 2>&1; then
              echo 'NEED_PKG:mariadb mariadb-client'
              exit 10
            fi
            if ! command -v mariadb-admin >/dev/null 2>&1 && ! command -v mysqladmin >/dev/null 2>&1; then
              echo 'NEED_PKG:mariadb-client'
              exit 10
            fi
            if command -v mariadb-admin >/dev/null 2>&1 && mariadb-admin --connect-timeout=3 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then
              echo 'ALREADY_RUNNING'
              exit 0
            fi
            if command -v mysqladmin >/dev/null 2>&1 && mysqladmin --connect-timeout=3 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then
              echo 'ALREADY_RUNNING'
              exit 0
            fi
            mkdir -p /run/mysqld /var/lib/mysql /var/log 2>/dev/null || true
            chown -R mysql:mysql /run/mysqld /var/lib/mysql /var/log 2>/dev/null || true
            chmod 755 /run/mysqld 2>/dev/null || true
            # 清理强杀（pkill -9 / 崩溃）遗留的 pid 与 socket：只在数据库无响应且 pid 对应进程不存在时删除，
            # 避免下次启动误判实例仍在运行或绑定旧 socket 失败。
            if [ -f /run/mysqld/mysqld.pid ]; then
              MPID=§(cat /run/mysqld/mysqld.pid 2>/dev/null || true)
              if [ -z "§MPID" ] || ! kill -0 "§MPID" 2>/dev/null; then
                rm -f /run/mysqld/mysqld.pid /run/mysqld/mysqld.sock /run/mysqld/mysqld.sock.lock
                echo 'STALE_PID_SOCKET_CLEANED'
              fi
            elif [ -e /run/mysqld/mysqld.sock ] || [ -S /run/mysqld/mysqld.sock ]; then
              rm -f /run/mysqld/mysqld.sock /run/mysqld/mysqld.sock.lock
              echo 'STALE_SOCKET_CLEANED'
            fi
            if [ ! -d /var/lib/mysql/mysql ]; then
              echo 'INITIALIZING_DATA_DIR'
              MINSTALL=$(command -v mariadb-install-db || command -v mysql_install_db || true)
              if [ -z "§MINSTALL" ]; then
                echo 'INIT_TOOL_MISSING'
                exit 12
              fi
              LOG=$(§MINSTALL --user=mysql --datadir=/var/lib/mysql --skip-test-db 2>&1)
              RC=§?
              if [ "§RC" != "0" ]; then
                echo "INIT_FAILED:§RC"
                echo "§LOG" | tail -n 15
                exit 11
              fi
            fi
            if [ ! -d /var/lib/mysql/mysql ]; then
              echo 'INIT_DIR_STILL_MISSING'
              exit 11
            fi
            chown -R mysql:mysql /var/lib/mysql /run/mysqld 2>/dev/null || true
            if [ ! -f /var/lib/mysql/.wizard-auth-ready ] && [ ! -f /var/lib/mysql/.wizard-init-auth.sql ]; then
              cat > /var/lib/mysql/.wizard-init-auth.sql <<'WIZARD_AUTH_SQL'
            ALTER USER 'root'@'localhost' IDENTIFIED VIA mysql_native_password USING '';
            CREATE USER IF NOT EXISTS 'root'@'127.0.0.1' IDENTIFIED VIA mysql_native_password USING '';
            GRANT ALL PRIVILEGES ON *.* TO 'root'@'127.0.0.1' WITH GRANT OPTION;
            FLUSH PRIVILEGES;
            WIZARD_AUTH_SQL
              chown mysql:mysql /var/lib/mysql/.wizard-init-auth.sql 2>/dev/null || true
              chmod 600 /var/lib/mysql/.wizard-init-auth.sql 2>/dev/null || true
            fi
            echo 'INIT_OK'
        """.trimIndent()
        return script.replace('§', '$')
    }

    /** 传给后台 job 常驻执行的前台守护进程命令（首次附带 --init-file 修正 root unix_socket 认证） */
    fun mariaDaemonCommand(): String =
        "INITARG=\"\"; " +
            "if [ -f /var/lib/mysql/.wizard-init-auth.sql ]; then INITARG=\"--init-file=/var/lib/mysql/.wizard-init-auth.sql\"; fi; " +
            "M=$(command -v mariadbd || command -v mysqld); " +
            "exec \"\$M\" --user=mysql --datadir=/var/lib/mysql " +
            "--socket=/run/mysqld/mysqld.sock --pid-file=/run/mysqld/mysqld.pid " +
            "--bind-address=127.0.0.1 --port=3306 --skip-networking=0 " +
            "--innodb-buffer-pool-size=64M --performance-schema=OFF --max-connections=40 " +
            "--innodb-flush-log-at-trx-commit=2 §INITARG".replace('§', '$')

    fun mariaReadyScript(): String =
        "if command -v mariadb-admin >/dev/null 2>&1 && " +
            "mariadb-admin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then echo READY; " +
            "elif command -v mysqladmin >/dev/null 2>&1 && " +
            "mysqladmin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then echo READY; " +
            "else echo NOT_READY; fi"

    /** 在单个容器会话内部循环等待 MariaDB ping 就绪，避免外层每秒新开一个 proot 会话 */
    fun mariaWaitReadyScript(seconds: Int = 30): String {
        val n = seconds.coerceIn(5, 60)
        val script = """
            i=0
            while [ §i -lt §N ]; do
              if mariadb-admin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1 || mysqladmin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then
                echo READY
                exit 0
              fi
              i=§((i+1))
              sleep 1
            done
            echo NOT_READY
            exit 1
        """.trimIndent().replace("§N", n.toString())
        return script.replace('§', '$')
    }

    /** 已运行但 root 认证被拒时停止旧守护进程以便用 --init-file 修复认证后重启 */
    fun stopMariaDaemonScript(): String =
        "mariadb-admin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock shutdown >/dev/null 2>&1 || true; " +
            "if [ -f /run/mysqld/mysqld.pid ]; then kill $(cat /run/mysqld/mysqld.pid) 2>/dev/null || true; fi; " +
            "sleep 2; rm -f /run/mysqld/mysqld.sock /run/mysqld/mysqld.pid"

    /** 仅当数据库无响应且 pid 对应进程已不存在时清理遗留 pid/socket，供启动失败后重试前自愈 */
    fun cleanStaleMariaFilesScript(): String {
        val script = """
            if mariadb-admin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1 || mysqladmin --connect-timeout=2 --socket=/run/mysqld/mysqld.sock ping >/dev/null 2>&1; then
              echo 'SERVER_RUNNING'
              exit 0
            fi
            MPID=""
            if [ -f /run/mysqld/mysqld.pid ]; then
              MPID=§(cat /run/mysqld/mysqld.pid 2>/dev/null || true)
            fi
            if [ -z "§MPID" ] || ! kill -0 "§MPID" 2>/dev/null; then
              rm -f /run/mysqld/mysqld.pid /run/mysqld/mysqld.sock /run/mysqld/mysqld.sock.lock
              echo 'STALE_CLEANED'
            else
              echo "PID_ALIVE:§MPID"
            fi
        """.trimIndent()
        return script.replace('§', '$')
    }

    fun mariaVersionScript(): String {
        val q = "'SELECT VERSION();'"
        return "mariadb --socket=/run/mysqld/mysqld.sock -uroot -N -e $q 2>/dev/null || " +
            "mysql --socket=/run/mysqld/mysqld.sock -uroot -N -e $q 2>/dev/null || true"
    }

    /** 就绪后删除一次性 init-file 并写入认证已初始化标记，避免后续重启覆盖用户自改密码 */
    fun markAuthReadyScript(): String =
        "rm -f /var/lib/mysql/.wizard-init-auth.sql && touch /var/lib/mysql/.wizard-auth-ready"

    fun isReadyOutput(output: String): Boolean =
        output.lineSequence().any { it.trim() == "READY" }

    fun parseReadyServiceMessage(jobSummary: String, version: String, alreadyRunning: Boolean): String {
        val prefix = if (alreadyRunning) "MariaDB 已在运行且健康检查通过（无需重复启动）。" else "MariaDB 已启动并通过就绪检查。"
        return buildString {
            append(prefix).append('\n')
            if (version.isNotBlank()) append("版本验证：").append(version.trim()).append('\n')
            append("监听：127.0.0.1:3306，Socket：/run/mysqld/mysqld.sock\n")
            if (!alreadyRunning) {
                append("账号说明：root 密码为空字符串 ''，可直接用 mariadb -uroot 或 127.0.0.1:3306 连接（PDO 传 'root' 和 '' 即可），无 proot socket 1698 认证问题。\n")
            }
            if (!alreadyRunning && jobSummary.isNotBlank()) {
                append("常驻后台任务：\n").append(jobSummary.trim()).append('\n')
            }
            append("下一步提示：服务已真实可用，不要再跑 rc-service/openrc（本容器无 init 系统）；" +
                "建库建表直接用 shell 执行 mariadb -uroot --socket=/run/mysqld/mysqld.sock -e \"CREATE DATABASE IF NOT EXISTS 库名 ...\"，" +
                "PHP 连接可用 127.0.0.1:3306 或该 socket。")
        }
    }
}
