package com.wizard.wmb.linux

import android.system.Os
import java.io.File

/**
 * 容器初始化时预置 PostgreSQL 向量数据库所需的脚本。
 *
 * rootfs 已内置 postgresql19 与 postgresql-pgvector，首次初始化只在本机创建
 * /var/lib/wizard/pgdata、启动数据库并建库建表；旧 rootfs 缺少组件时才走 apk
 * 兜底安装。终端、工具和记忆功能共用同一个容器。
 */
internal object MemoryDbProvision {

    const val DATA_DIR = "/var/lib/wizard"
    const val LEGACY_DATA_DIR = "/var/lib/riolu"
    const val PGDATA = "/var/lib/wizard/pgdata"
    const val PGPORT = "54329"
    const val DATABASE = "wizard_memory"
    const val LEGACY_DATABASE = "riolu_memory"
    const val DB_USER = "postgres"
    /**
     * PostgreSQL 监听的本机 Unix socket 目录，只供容器内本机连接，不对外暴露。
     *
     * 必须放在 rootfs 内的固定目录而不是 /tmp：容器把 /tmp 按工作区绑定到各自独立的宿主目录，
     * 放在 /tmp 时跨工作区的常驻数据库连接会看不到 socket。
     */
    const val SOCKET_DIR = "/var/lib/wizard/run"
    const val MARKER = "/var/lib/wizard/.provisioned"
    const val RUNTIME_MARKER = "/var/lib/wizard/.runtime"
    const val MIRROR_MARKER = "/var/lib/wizard/.apk-mirror"
    const val SKILLS_DIR = "/var/lib/wizard/skills"
    const val LEGACY_SHM_LIB = "/usr/lib/libriolu_shm.so"
    const val SHM_LIB = "/usr/lib/libwizard_shm.so"
    const val SCHEMA_VERSION = 6
    const val BUNDLED_PG_MAJOR = 19
    const val BUNDLED_POSTGRES = "19.0-r1"
    const val BUNDLED_PGVECTOR = "0.8.7-r0"
    /** 官方软件源，镜像安装失败时兜底重试 */
    const val OFFICIAL_REPOS = "https://dl-cdn.alpinelinux.org/alpine"

    /** SLIRP 内置 DNS（首选）；解析瞬时不可用时由下面两个公共 DNS 兜底 */
    const val DNS_SLIRP = "10.0.2.3"
    const val DNS_FALLBACK_PRIMARY = "223.5.5.5"
    const val DNS_FALLBACK_SECONDARY = "8.8.8.8"

    fun markerFile(rootfsDir: File): File = File(rootfsDir, MARKER.removePrefix("/"))

    /** 读取根文件系统里已完成的表结构版本，旧版容器或未预置时为 0 */
    fun markerSchema(rootfsDir: File): Int {
        val file = markerFile(rootfsDir)
        if (!file.isFile) return 0
        return runCatching { file.readText().trim().toIntOrNull() ?: 0 }.getOrDefault(0)
    }

    fun runtimeMarkerFile(rootfsDir: File): File = File(rootfsDir, RUNTIME_MARKER.removePrefix("/"))

    /** 记录完成预置时的 rootfs 版本；升级 rootfs 后版本变化会触发重新迁移检查 */
    fun runtimeMarker(rootfsDir: File): String {
        val file = runtimeMarkerFile(rootfsDir)
        if (!file.isFile) return ""
        return runCatching { file.readText().trim() }.getOrDefault("")
    }

    /** 表结构已是当前版本，且预置记录对应当前 rootfs 版本 */
    fun isProvisioned(rootfsDir: File, runtimeVersion: String): Boolean =
        markerSchema(rootfsDir) == SCHEMA_VERSION &&
            runtimeVersion.isNotBlank() &&
            runtimeMarker(rootfsDir) == runtimeVersion

    /** 诊断用：把记忆库标记的当前状态拼成一行，便于定位未就绪原因 */
    fun provisionStatus(rootfsDir: File, runtimeVersion: String): String =
        "schema=" + markerSchema(rootfsDir) + "（目标 " + SCHEMA_VERSION + "）" +
            "，环境记录=" + runtimeMarker(rootfsDir).ifBlank { "无" } +
            "，目标环境=" + runtimeVersion.ifBlank { "无" }

    /**
     * 检查 rootfs 里是否已经带有 PostgreSQL 与 pgvector 运行文件。
     *
     * 新环境包在构建时内置好组件，这里只查文件是否存在；旧环境包没有内置时会
     * 返回缺失列表，由调用方决定走兼容安装还是给出明确诊断。
     */
    fun missingBundledComponents(rootfsDir: File): List<String> = buildList {
        val required = listOf(
            "usr/libexec/postgresql/postgres",
            "usr/libexec/postgresql/initdb",
            "usr/libexec/postgresql/pg_ctl",
            "usr/libexec/postgresql/psql",
            "usr/lib/postgresql19/vector.so",
            "usr/share/postgresql19/extension/vector.control",
        )
        required.forEach { path ->
            if (!existsInRootfs(rootfsDir, path)) add("/$path")
        }
    }

    fun hasPostgresRuntime(rootfsDir: File): Boolean = missingBundledComponents(rootfsDir).isEmpty()

    private fun existsInRootfs(rootfsDir: File, relativePath: String): Boolean {
        val file = File(rootfsDir, relativePath)
        if (file.exists()) return true
        val path = file.toPath()
        if (!java.nio.file.Files.isSymbolicLink(path)) return false
        val target = runCatching { java.nio.file.Files.readSymbolicLink(path).toString() }.getOrNull() ?: return false
        if (target.startsWith("/")) {
            return File(rootfsDir, target.removePrefix("/")).exists()
        }
        return file.parentFile?.let { File(it, target).exists() } ?: false
    }

    /**
     * 安装用户态 SysV 共享内存兼容库。
     *
     * Android/proot 可能直接拒绝 shmget，而 PostgreSQL 即使主共享内存使用 mmap，
     * 仍需要一个很小的 SysV 段做进程发现，因此该库必须在 initdb 与 postgres 启动前就位。
     */
    fun installShim(rootfsDir: File, source: File): Boolean = runCatching {
        if (!source.isFile || source.length() == 0L) return false
        val target = File(rootfsDir, SHM_LIB.removePrefix("/"))
        target.parentFile?.mkdirs()
        source.inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.setReadable(true, false)
        target.setExecutable(true, false)
        File(rootfsDir, LEGACY_SHM_LIB.removePrefix("/")).delete()
        true
    }.getOrDefault(false)

    fun shmPreloadExport(): String = """
        if [ -f "$SHM_LIB" ]; then
          export LD_PRELOAD="$SHM_LIB${'$'}{LD_PRELOAD:+:${'$'}LD_PRELOAD}"
        fi
    """.trimIndent()

    /**
     * 幂等写入 guest 的 resolv.conf：SLIRP 内置 DNS 作为首选，公共 DNS 作为兜底，
     * 并配置解析超时、重试与轮换，避免只写 10.0.2.3 时 SLIRP DNS 瞬时不可用导致单条
     * nameserver 直接解析失败。guest 脚本（init / wmb-guest-setup）会写同一套清单，
     * 宿主在 apk/联网前再覆盖一次，兼容旧 rootfs 上的单 DNS 配置。
     */
    fun guestDnsScript(): String = """
        mkdir -p /etc
        printf 'nameserver $DNS_SLIRP\nnameserver $DNS_FALLBACK_PRIMARY\nnameserver $DNS_FALLBACK_SECONDARY\noptions timeout:2 attempts:3 rotate\n' > /etc/resolv.conf
    """.trimIndent()

    /**
     * 校验已记录的镜像标记是否仍与当前 repositories 一致：
     * marker 首字段为镜像 BASE，repositories 非空且每条有效源都仍指向该 BASE 时才算有效。
     * marker 缺失、repositories 被重置回官方源、或镜像源被改走时返回 false，触发重新探测。
     */
    fun mirrorStillValid(markerContent: String?, repositoriesContent: String?): Boolean {
        val markerBase = markerContent?.trim()?.substringBefore(' ')?.trim().orEmpty()
        if (markerBase.isEmpty()) return false
        val repos = repositoriesContent?.trim().orEmpty()
        if (repos.isEmpty()) return false
        val lines = repos.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.isEmpty()) return false
        return lines.all { it.startsWith(markerBase) }
    }

    /**
     * 把容器内的 apk 软件源切换成可用的国内镜像。
     *
     * 逐个探测镜像上的 APKINDEX，优先阿里云、腾讯云、清华、中科大与华为云，
     * 都不通时保留原有官方源。成功后写入标记；标记与 repositories 仍匹配时直接复用，
     * repositories 被重置（数据盘重新播种等）后自动失效重探。
     */
    fun mirrorScript(): String = """
        set -e
        mkdir -p /var/lib/wizard /etc/apk
        MARKER_BASE=""
        if [ -f $MIRROR_MARKER ]; then
          MARKER_BASE="$(awk 'NR==1{print ${'$'}1}' $MIRROR_MARKER 2>/dev/null || true)"
        fi
        if [ -n "${'$'}MARKER_BASE" ] && [ -s /etc/apk/repositories ]; then
          if grep -Fq "${'$'}MARKER_BASE" /etc/apk/repositories; then exit 0; fi
        fi
        VER="v$(cut -d. -f1,2 /etc/alpine-release 2>/dev/null || echo 3.25)"
        case "${'$'}VER" in
          v[0-9]*.[0-9]*) ;;
          *) VER="v3.25" ;;
        esac
        ARCH="$(apk --print-arch 2>/dev/null || uname -m)"
        [ -n "${'$'}ARCH" ] || ARCH="aarch64"
        CHOSEN=""
        for BASE in \
          https://mirrors.aliyun.com/alpine \
          https://mirrors.cloud.tencent.com/alpine \
          https://mirrors.tuna.tsinghua.edu.cn/alpine \
          https://mirrors.ustc.edu.cn/alpine \
          https://repo.huaweicloud.com/alpine \
          http://mirrors.aliyun.com/alpine \
          http://mirrors.cloud.tencent.com/alpine \
          http://mirrors.ustc.edu.cn/alpine \
          https://dl-cdn.alpinelinux.org/alpine; do
          if wget -q -T 5 -O /dev/null "${'$'}BASE/${'$'}VER/main/${'$'}ARCH/APKINDEX.tar.gz" 2>/dev/null && \
             wget -q -T 5 -O /dev/null "${'$'}BASE/${'$'}VER/community/${'$'}ARCH/APKINDEX.tar.gz" 2>/dev/null; then
            CHOSEN="${'$'}BASE"
            break
          fi
        done
        if [ -z "${'$'}CHOSEN" ]; then exit 0; fi
        printf '%s\n' "${'$'}CHOSEN/${'$'}VER/main" "${'$'}CHOSEN/${'$'}VER/community" > /etc/apk/repositories
        printf '%s %s\n' "${'$'}CHOSEN" "${'$'}VER" > $MIRROR_MARKER
    """.trimIndent()

    /** 切回 Alpine 官方源，镜像安装失败时兜底 */
    fun officialRepositoriesScript(): String = """
        mkdir -p /etc/apk /var/lib/wizard
        VER="v$(cut -d. -f1,2 /etc/alpine-release 2>/dev/null || echo 3.25)"
        case "${'$'}VER" in
          v[0-9]*.[0-9]*) ;;
          *) VER="v3.25" ;;
        esac
        printf '%s\n' "$OFFICIAL_REPOS/${'$'}VER/main" "$OFFICIAL_REPOS/${'$'}VER/community" > /etc/apk/repositories
        rm -f $MIRROR_MARKER
    """.trimIndent()

    private fun passwdEntry(runtimeUid: Int): String =
        "wizard:x:$runtimeUid:$runtimeUid:Wizard Container:/root:/bin/sh"

    private fun groupEntry(runtimeUid: Int): String = "wizard:x:$runtimeUid:"

    /**
     * 宿主 rootfs 内补运行时用户条目，并准备记忆库目录。
     *
     * 解包后的 rootfs 仍在应用数据目录内，直接写本机文件可保留后续会话与重试结果；
     * 返回值只表示本机文件写入是否成功，容器内权限映射由 [userSetupScript] 完成。
     */
    fun ensureContainerUser(rootfsDir: File, runtimeUid: Int): Boolean = runCatching {
        // 旧版本使用 /var/lib/riolu，首次运行新版本时整体迁移到 /var/lib/wizard。
        migrateLegacyDataDir(rootfsDir)
        val etc = File(rootfsDir, "etc")
        etc.mkdirs()
        val passwd = File(etc, "passwd")
        val group = File(etc, "group")
        if (!passwd.isFile) passwd.writeText("root:x:0:0:root:/root:/bin/sh\n")
        if (!group.isFile) group.writeText("root:x:0:\n")
        replaceLegacyUser(passwd, runtimeUid, passwdEntry(runtimeUid))
        replaceLegacyUser(group, runtimeUid, groupEntry(runtimeUid))
        appendIfMissing(passwd, passwdEntry(runtimeUid))
        appendIfMissing(group, groupEntry(runtimeUid))
        val dataDir = File(rootfsDir, DATA_DIR.removePrefix("/"))
        dataDir.mkdirs()
        dataDir.setReadable(true, false)
        dataDir.setExecutable(true, false)
        dataDir.setWritable(true, false)
        val pgData = File(rootfsDir, PGDATA.removePrefix("/"))
        pgData.mkdirs()
        val skillsDir = File(rootfsDir, SKILLS_DIR.removePrefix("/"))
        skillsDir.mkdirs()
        skillsDir.setReadable(true, false)
        skillsDir.setWritable(true, false)
        skillsDir.setExecutable(true, false)
        // 宿主侧直接设定权限：/var/lib/wizard 与 skills 0755，pgdata 0700。
        // rootfs 由应用解压，文件本来就属于应用 uid（即容器运行 uid），无需再进容器 chown。
        runCatching { Os.chmod(dataDir.absolutePath, 493) } // 0755
        runCatching { Os.chmod(pgData.absolutePath, 448) } // 0700
        runCatching { Os.chmod(skillsDir.absolutePath, 493) } // 0755
        true
    }.getOrDefault(false)

    /** 宿主侧是否已完成用户条目、记忆库与技能目录准备（含权限） */
    fun isHostDirectoryReady(rootfsDir: File, runtimeUid: Int): Boolean =
        hasContainerUser(rootfsDir, runtimeUid) &&
            File(rootfsDir, DATA_DIR.removePrefix("/")).isDirectory &&
            File(rootfsDir, PGDATA.removePrefix("/")).isDirectory &&
            File(rootfsDir, SKILLS_DIR.removePrefix("/")).isDirectory

    /** 把旧版 /var/lib/riolu 搬到 /var/lib/wizard；已有新目录时不覆盖 */
    internal fun migrateLegacyDataDir(rootfsDir: File) {
        val legacy = File(rootfsDir, LEGACY_DATA_DIR.removePrefix("/"))
        val current = File(rootfsDir, DATA_DIR.removePrefix("/"))
        if (!legacy.exists()) return
        if (current.exists()) {
            // 旧流程里的脚本可能先创建过空的 /var/lib/wizard，空目录不应阻止迁移
            if (current.list()?.isNotEmpty() == true) return
            if (!current.deleteRecursively()) return
        }
        if (legacy.renameTo(current)) return
        runCatching {
            legacy.copyRecursively(current, overwrite = false)
            legacy.deleteRecursively()
        }
    }

    /** 把旧品牌用户名改成 wizard，避免旧环境包继续保留 riolu 条目 */
    private fun replaceLegacyUser(file: File, runtimeUid: Int, replacement: String) {
        if (!file.isFile) return
        val legacyPrefix = "riolu:x:$runtimeUid:"
        val lines = file.readLines()
        if (lines.none { it.startsWith(legacyPrefix) }) return
        val updated = lines.map { if (it.startsWith(legacyPrefix)) replacement else it }
        file.writeText(updated.joinToString("\n", postfix = "\n"))
    }

    /** 容器内是否已存在该运行时 uid 的用户条目 */
    fun hasContainerUser(rootfsDir: File, runtimeUid: Int): Boolean =
        hasContainerPasswd(rootfsDir, runtimeUid) && hasContainerGroup(rootfsDir, runtimeUid)

    fun hasContainerPasswd(rootfsDir: File, runtimeUid: Int): Boolean = runCatching {
        File(rootfsDir, "etc/passwd").let {
            it.isFile && it.readLines().any { line -> line.startsWith("wizard:x:$runtimeUid:") }
        }
    }.getOrDefault(false)

    fun hasContainerGroup(rootfsDir: File, runtimeUid: Int): Boolean = runCatching {
        File(rootfsDir, "etc/group").let {
            it.isFile && it.readLines().any { line -> line.startsWith("wizard:x:$runtimeUid:") }
        }
    }.getOrDefault(false)

    private fun appendIfMissing(file: File, line: String) {
        val existing = file.readText()
        if (existing.lines().any { it == line }) return
        val needsNewline = existing.isNotEmpty() && !existing.endsWith("\n")
        file.appendText(if (needsNewline) "\n$line\n" else "$line\n")
    }

    /**
     * 容器内用户与目录准备脚本：以 fakeRoot 运行，给运行时 uid 补 passwd/group 条目，
     * 并把记忆库目录归属到该 uid，避免 PostgreSQL 初始化时查不到当前用户。
     */
    fun userSetupScript(runtimeUid: Int): String = """
        set -e
        echo "[wizard] 准备容器用户与目录"
        mkdir -p $DATA_DIR "$PGDATA" $SOCKET_DIR $SKILLS_DIR
        grep -q ":x:$runtimeUid:" /etc/passwd 2>/dev/null || echo '${passwdEntry(runtimeUid)}' >> /etc/passwd
        grep -q ":x:$runtimeUid:" /etc/group 2>/dev/null || echo '${groupEntry(runtimeUid)}' >> /etc/group
        chown $runtimeUid:$runtimeUid $DATA_DIR "$PGDATA" $SOCKET_DIR $SKILLS_DIR 2>/dev/null || true
        chmod 755 $DATA_DIR $SKILLS_DIR
        chmod 700 "$PGDATA"
        echo "[wizard] 容器用户与目录准备完成"
    """.trimIndent()

    /**
     * 容器用户与软件包安装脚本：以 root 角色运行，先补齐用户条目与目录，再安装 PostgreSQL。
     *
     * 下载缓存保留在 /var/lib/wizard/apk-cache，网络缓慢或中途失败后重试不必从头下载；
     * apk 输出同时写入 apk.log 并回传会话，超时被杀时宿主仍能读取日志尾部定位原因。
     */
    fun packageScript(runtimeUid: Int): String = """
        ${userSetupScript(runtimeUid)}
        set -o pipefail
        mkdir -p $DATA_DIR/apk-cache
        : > $DATA_DIR/apk.log
        install_packages() {
          apk add --cache-dir $DATA_DIR/apk-cache --cache-packages --timeout 60 postgresql19 postgresql-pgvector curl 2>&1 | tee -a $DATA_DIR/apk.log
        }
        if ! install_packages; then
          sleep 2
          if ! install_packages; then
            echo "__APK_INSTALL_FAILED__"
            tail -n 40 $DATA_DIR/apk.log
            exit 1
          fi
        fi
    """.trimIndent()

    /** 数据库初始化与结构迁移脚本：以普通容器用户运行，重复执行不会丢数据 */
    fun databaseInitScript(runtimeVersion: String): String = """
        set -e
        PGDATA="$PGDATA"
        ${shmPreloadExport()}
        mkdir -p /var/lib/wizard "$PGDATA" "$SOCKET_DIR"
        PG_BIN=/usr/libexec/postgresql
        if [ -f "${'$'}PG_BIN/postgres.real" ]; then
          rm -f "${'$'}PG_BIN/postgres"
          mv "${'$'}PG_BIN/postgres.real" "${'$'}PG_BIN/postgres"
        fi
        if [ ! -f "$PGDATA/PG_VERSION" ]; then
          /usr/bin/initdb -D "$PGDATA" -U $DB_USER --auth=trust --encoding=UTF8 --locale=C >/var/lib/wizard/initdb.log 2>&1 || {
            tail -n 30 /var/lib/wizard/initdb.log
            exit 1
          }
        fi
        if ! grep -q -E "wizard-memory|riolu-memory" "$PGDATA/postgresql.conf"; then
          printf '\n# wizard-memory\nlisten_addresses = %s\nport = $PGPORT\nunix_socket_directories = %s\nshared_buffers = 16MB\nmax_connections = 20\n' "''" "'$SOCKET_DIR'" >> "$PGDATA/postgresql.conf"
        fi
        if ! /usr/bin/pg_ctl -D "$PGDATA" status >/dev/null 2>&1; then
          /usr/bin/pg_ctl -D "$PGDATA" -l /var/lib/wizard/postgres.log -o "-c port=$PGPORT -c unix_socket_directories=$SOCKET_DIR -c listen_addresses=" -w start >/dev/null || {
            tail -n 30 /var/lib/wizard/postgres.log 2>/dev/null || true
            exit 1
          }
        fi
        cleanup() {
          /usr/bin/pg_ctl -D "$PGDATA" -m fast -w stop >/dev/null 2>&1 || true
        }
        trap cleanup EXIT
        if ! /usr/bin/psql -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname='$DATABASE'" | grep -q 1; then
          if /usr/bin/psql -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname='$LEGACY_DATABASE'" | grep -q 1; then
            /usr/bin/psql -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d postgres -v ON_ERROR_STOP=1 -c "ALTER DATABASE $LEGACY_DATABASE RENAME TO $DATABASE;" >/dev/null
          else
            /usr/bin/psql -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d postgres -v ON_ERROR_STOP=1 -c "CREATE DATABASE $DATABASE;" >/dev/null
          fi
        fi
        /usr/bin/psql -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d $DATABASE -v ON_ERROR_STOP=1 >/dev/null <<'SQL'
CREATE EXTENSION IF NOT EXISTS vector;
DO $$
BEGIN
  IF to_regclass('public.wizard_memories') IS NULL AND to_regclass('public.riolu_memories') IS NOT NULL THEN
    ALTER TABLE public.riolu_memories RENAME TO wizard_memories;
  END IF;
  IF to_regclass('public.wizard_memory_promotions') IS NULL AND to_regclass('public.riolu_memory_promotions') IS NOT NULL THEN
    ALTER TABLE public.riolu_memory_promotions RENAME TO wizard_memory_promotions;
  END IF;
  IF to_regclass('public.riolu_memories_pkey') IS NOT NULL AND to_regclass('public.wizard_memories_pkey') IS NULL THEN
    ALTER TABLE public.wizard_memories RENAME CONSTRAINT riolu_memories_pkey TO wizard_memories_pkey;
  END IF;
  IF to_regclass('public.riolu_memory_promotions_pkey') IS NOT NULL AND to_regclass('public.wizard_memory_promotions_pkey') IS NULL THEN
    ALTER TABLE public.wizard_memory_promotions RENAME CONSTRAINT riolu_memory_promotions_pkey TO wizard_memory_promotions_pkey;
  END IF;
  IF to_regclass('public.riolu_memories_id_seq') IS NOT NULL AND to_regclass('public.wizard_memories_id_seq') IS NULL THEN
    ALTER SEQUENCE public.riolu_memories_id_seq RENAME TO wizard_memories_id_seq;
  END IF;
  IF to_regclass('public.riolu_memory_promotions_id_seq') IS NOT NULL AND to_regclass('public.wizard_memory_promotions_id_seq') IS NULL THEN
    ALTER SEQUENCE public.riolu_memory_promotions_id_seq RENAME TO wizard_memory_promotions_id_seq;
  END IF;
END $$;
DROP INDEX IF EXISTS riolu_memories_workspace_idx;
DROP INDEX IF EXISTS riolu_memories_scope_idx;
DROP INDEX IF EXISTS riolu_memories_embedding_idx;
DROP INDEX IF EXISTS riolu_memories_kind_idx;
DROP INDEX IF EXISTS riolu_memories_hash_idx;
DROP INDEX IF EXISTS riolu_memory_promotions_status_idx;
CREATE TABLE IF NOT EXISTS wizard_memories (
  id BIGSERIAL PRIMARY KEY,
  content TEXT NOT NULL,
  embedding vector(256) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS kind TEXT NOT NULL DEFAULT 'fact';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS importance REAL NOT NULL DEFAULT 0.5;
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS source TEXT NOT NULL DEFAULT '';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS content_hash TEXT NOT NULL DEFAULT '';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS access_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS last_accessed TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS active BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS workspace_id TEXT NOT NULL DEFAULT 'default';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS scope TEXT NOT NULL DEFAULT 'workspace';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS scope_key TEXT NOT NULL DEFAULT 'default';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS parent_workspace_id TEXT;
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS promoted_from TEXT NOT NULL DEFAULT '';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS status TEXT NOT NULL DEFAULT 'active';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS superseded_by BIGINT NOT NULL DEFAULT 0;
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS merged_from TEXT NOT NULL DEFAULT '';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS change_reason TEXT NOT NULL DEFAULT '';
ALTER TABLE wizard_memories ADD COLUMN IF NOT EXISTS version INTEGER NOT NULL DEFAULT 1;
UPDATE wizard_memories SET workspace_id = 'default' WHERE workspace_id IS NULL OR workspace_id = '';
UPDATE wizard_memories SET scope = 'workspace' WHERE scope IS NULL OR scope = '';
UPDATE wizard_memories SET scope_key = workspace_id WHERE scope = 'workspace' AND (scope_key IS NULL OR scope_key = '' OR scope_key = 'default');
UPDATE wizard_memories SET parent_workspace_id = workspace_id WHERE scope = 'conversation' AND (parent_workspace_id IS NULL OR parent_workspace_id = '');
UPDATE wizard_memories SET parent_workspace_id = NULL WHERE scope = 'workspace' AND parent_workspace_id = '';
UPDATE wizard_memories SET status = CASE WHEN active THEN 'active' ELSE 'archived' END
 WHERE status IS NULL OR status = '' OR (active = FALSE AND status = 'active' AND COALESCE(superseded_by, 0) = 0 AND COALESCE(change_reason, '') = '');
CREATE INDEX IF NOT EXISTS wizard_memories_workspace_idx ON wizard_memories(workspace_id);
CREATE INDEX IF NOT EXISTS wizard_memories_scope_idx ON wizard_memories(scope, scope_key, active);
UPDATE wizard_memories SET content_hash = encode(sha256(convert_to(regexp_replace(lower(btrim(content, E' \t\r\n')), '\s+', ' ', 'g'), 'UTF8')), 'hex') WHERE content_hash = '';
DROP INDEX IF EXISTS wizard_memories_embedding_idx;
CREATE INDEX wizard_memories_embedding_idx
  ON wizard_memories USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 128);
CREATE INDEX IF NOT EXISTS wizard_memories_kind_idx ON wizard_memories(kind);
CREATE INDEX IF NOT EXISTS wizard_memories_hash_idx ON wizard_memories(content_hash);
CREATE INDEX IF NOT EXISTS wizard_memories_status_idx ON wizard_memories(status, scope, scope_key);
CREATE TABLE IF NOT EXISTS wizard_memory_promotions (
  id BIGSERIAL PRIMARY KEY,
  content TEXT NOT NULL,
  kind TEXT NOT NULL DEFAULT 'fact',
  importance REAL NOT NULL DEFAULT 0.5,
  content_hash TEXT NOT NULL DEFAULT '',
  target_scope TEXT NOT NULL DEFAULT 'global',
  source_conversation_id TEXT NOT NULL DEFAULT '',
  source_memory_id BIGINT NOT NULL DEFAULT 0,
  promoted_from TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'pending',
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  decided_at TIMESTAMPTZ
);
ALTER TABLE wizard_memory_promotions ADD COLUMN IF NOT EXISTS operation TEXT NOT NULL DEFAULT 'add';
ALTER TABLE wizard_memory_promotions ADD COLUMN IF NOT EXISTS target_memory_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE wizard_memory_promotions ADD COLUMN IF NOT EXISTS merged_ids TEXT NOT NULL DEFAULT '';
ALTER TABLE wizard_memory_promotions ADD COLUMN IF NOT EXISTS change_reason TEXT NOT NULL DEFAULT '';
CREATE INDEX IF NOT EXISTS wizard_memory_promotions_status_idx ON wizard_memory_promotions(status, created_at);
SQL
        mkdir -p /var/lib/wizard
        echo "$SCHEMA_VERSION" > "$MARKER"
        printf '%s\n' ${shellQuote(runtimeVersion)} > $RUNTIME_MARKER
    """.trimIndent()

    /**
     * 记忆库常驻服务启动命令：在一条长会话里前台运行 PostgreSQL。
     *
     * 以前每次记忆读写都走 pg_ctl start/stop 冷启动再关库，proot 下光启动就要数秒到数十秒，
     * 真机繁忙时很容易撞上 60 秒超时。改为由 [MemoryDbRuntime] 维持一条常驻会话，
     * 查询只发一条 psql；这里负责清理上次异常退出留下的锁文件并以普通容器用户身份 exec 前台进程。
     */
    fun memoryServerCommand(): String = """
        PGDATA="$PGDATA"
        ${shmPreloadExport()}
        mkdir -p /var/lib/wizard "$PGDATA" "$SOCKET_DIR"
        PG_BIN=/usr/libexec/postgresql
        if [ -f "${'$'}PG_BIN/postgres.real" ]; then
          rm -f "${'$'}PG_BIN/postgres"
          mv "${'$'}PG_BIN/postgres.real" "${'$'}PG_BIN/postgres"
        fi
        if [ -f "${'$'}PGDATA/postmaster.pid" ]; then
          pgpid=""
          read -r pgpid < "${'$'}PGDATA/postmaster.pid" 2>/dev/null || true
          if [ -z "${'$'}pgpid" ] || ! kill -0 "${'$'}pgpid" 2>/dev/null; then
            rm -f "${'$'}PGDATA/postmaster.pid" "$SOCKET_DIR/.s.PGSQL.$PGPORT" "$SOCKET_DIR/.s.PGSQL.$PGPORT.lock"
          fi
        fi
        # 显式指定端口、socket 目录并关闭 TCP 监听：兼容旧环境包里写死 /tmp socket 的 postgresql.conf
        exec /usr/bin/postgres -D "${'$'}PGDATA" -c port=$PGPORT -c unix_socket_directories=$SOCKET_DIR -c listen_addresses= >/var/lib/wizard/postgres.log 2>&1
    """.trimIndent()

    /** 单条记忆库 SQL：只执行 psql，不再负责启停数据库（连接由 [MemoryDbRuntime] 维持） */
    fun psqlQueryScript(sql: String, tupleOnly: Boolean = false): String {
        val flags = if (tupleOnly) "-qAt -F '\t'" else "-q -P pager=off"
        return "PGOPTIONS='-c hnsw.ef_search=80' /usr/bin/psql -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d $DATABASE -v ON_ERROR_STOP=1 $flags -c ${shellQuote(sql)}"
    }

    /** 探测常驻 PostgreSQL 是否已可接受连接（只走本机 Unix socket，不对外暴露端口） */
    fun pingServerScript(): String =
        "/usr/bin/pg_isready -h $SOCKET_DIR -p $PGPORT -U $DB_USER -d $DATABASE -q"

    /**
     * rootfs 升级前停止会写数据目录的数据库服务，保证备份的 PGDATA / MariaDB 数据是一致快照。
     * 全部为尽力而为：没有安装或本来没启动时直接跳过，停服失败也不会阻止后续步骤给出明确诊断。
     */
    fun stopRuntimeServicesScript(): String = """
        PGCTL=/usr/bin/pg_ctl
        [ -x "${'$'}PGCTL" ] || PGCTL=/usr/libexec/postgresql/pg_ctl
        if [ -d "$PGDATA" ] && [ -x "${'$'}PGCTL" ]; then
          "${'$'}PGCTL" -D "$PGDATA" -m fast -w -t 15 stop >/dev/null 2>&1 || true
        fi
        if [ -f "$PGDATA/postmaster.pid" ]; then
          pgpid=""
          read -r pgpid < "$PGDATA/postmaster.pid" 2>/dev/null || true
          if [ -n "${'$'}pgpid" ] && kill -0 "${'$'}pgpid" 2>/dev/null; then
            kill -TERM "${'$'}pgpid" 2>/dev/null || true
            i=0
            while kill -0 "${'$'}pgpid" 2>/dev/null && [ "${'$'}i" -lt 10 ]; do
              sleep 1
              i=${'$'}((i + 1))
            done
            if kill -0 "${'$'}pgpid" 2>/dev/null; then
              kill -KILL "${'$'}pgpid" 2>/dev/null || true
            fi
          fi
          rm -f "$PGDATA/postmaster.pid" "$SOCKET_DIR/.s.PGSQL.$PGPORT" "$SOCKET_DIR/.s.PGSQL.$PGPORT.lock"
        fi
        rm -f "$SOCKET_DIR/.s.PGSQL.$PGPORT" "$SOCKET_DIR/.s.PGSQL.$PGPORT.lock"
        ADMIN=""
        if command -v mariadb-admin >/dev/null 2>&1; then
          ADMIN=mariadb-admin
        elif command -v mysqladmin >/dev/null 2>&1; then
          ADMIN=mysqladmin
        fi
        if [ -n "${'$'}ADMIN" ] && [ -S /run/mysqld/mysqld.sock ]; then
          if command -v timeout >/dev/null 2>&1; then
            timeout 8 "${'$'}ADMIN" --protocol=socket -S /run/mysqld/mysqld.sock -u root shutdown >/dev/null 2>&1 || true
          else
            "${'$'}ADMIN" --protocol=socket -S /run/mysqld/mysqld.sock -u root shutdown >/dev/null 2>&1 || true
          fi
        fi
        echo wizard-services-stopped
    """.trimIndent()

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
