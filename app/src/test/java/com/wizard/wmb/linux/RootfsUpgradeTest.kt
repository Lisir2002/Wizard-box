package com.wizard.wmb.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files

class RootfsUpgradeTest {

    private fun tempDir(name: String): File =
        Files.createTempDirectory("riolu-rootfs-$name").toFile()

    private fun File.write(relative: String, content: String) {
        val file = File(this, relative)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    @Test
    fun 升级前完整复制并校验记忆数据() {
        val base = tempDir("copy")
        try {
            val old = File(base, "old")
            val staging = File(base, "staging")
            old.write("var/lib/wizard/pgdata/PG_VERSION", "19\n")
            old.write("var/lib/wizard/pgdata/base/1/1259", "catalog-data")
            old.write("var/lib/wizard/.provisioned", "4\n")
            old.write("var/lib/wizard/logs/init.log", "done")
            staging.write("var/lib/wizard/.keep", "new-rootfs")

            val stats = RootfsUpgrade.preserveData(old, staging)
            assertEquals(4, stats.files)
            assertEquals("19", File(staging, "var/lib/wizard/pgdata/PG_VERSION").readText().trim())
            assertEquals(
                "catalog-data",
                File(staging, "var/lib/wizard/pgdata/base/1/1259").readText(),
            )
            assertEquals("4", File(staging, "var/lib/wizard/.provisioned").readText().trim())
            assertEquals("new-rootfs", File(staging, "var/lib/wizard/.keep").readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 升级备份跳过运行中的UnixSocket与运行时目录() {
        val base = tempDir("socket")
        try {
            val old = File(base, "old")
            val staging = File(base, "staging")
            old.write("var/lib/wizard/pgdata/PG_VERSION", "19\n")
            old.write("var/lib/wizard/logs/init.log", "done")
            old.write("var/lib/wizard/run/.s.PGSQL.54329.lock", "54329")
            val socket = File(old, "var/lib/wizard/run/.s.PGSQL.54329")
            socket.parentFile?.mkdirs()
            val channel = try {
                // Android 的编译桩没有 open(ProtocolFamily) 重载，JVM 测试里反射调用真实 JDK 实现
                val open = ServerSocketChannel::class.java.getMethod("open", java.net.ProtocolFamily::class.java)
                (open.invoke(null, StandardProtocolFamily.UNIX) as ServerSocketChannel).also {
                    it.bind(UnixDomainSocketAddress.of(socket.toPath()))
                }
            } catch (_: Throwable) {
                return
            }
            try {
                assertTrue("应成功创建 Unix socket 测试文件", socket.exists())
                val stats = RootfsUpgrade.preserveData(old, staging)
                assertEquals(2, stats.files)
                assertEquals("19", File(staging, "var/lib/wizard/pgdata/PG_VERSION").readText().trim())
                assertFalse(File(staging, "var/lib/wizard/run/.s.PGSQL.54329").exists())
                assertFalse(File(staging, "var/lib/wizard/run/.s.PGSQL.54329.lock").exists())
            } finally {
                channel.close()
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 升级前后保留MariaDB数据与Web及PHP配置() {
        val base = tempDir("extra")
        try {
            val old = File(base, "old")
            val staging = File(base, "staging")
            old.write("var/lib/wizard/pgdata/PG_VERSION", "19\n")
            old.write("var/lib/mysql/mysql/user.MYD", "prizes")
            old.write("etc/mysql/my.cnf", "custom-mysql")
            old.write("etc/nginx/http.d/default.conf", "custom-nginx")
            old.write("etc/php85/conf.d/custom.ini", "extension=redis")
            old.write("var/www/index.php", "<?php echo 1;")
            staging.write("etc/nginx/http.d/new-default.conf", "new-rootfs-default")

            val stats = RootfsUpgrade.preserveData(old, staging)
            assertEquals(6, stats.files)
            assertEquals("prizes", File(staging, "var/lib/mysql/mysql/user.MYD").readText())
            assertEquals("custom-mysql", File(staging, "etc/mysql/my.cnf").readText())
            assertEquals("custom-nginx", File(staging, "etc/nginx/http.d/default.conf").readText())
            assertEquals("extension=redis", File(staging, "etc/php85/conf.d/custom.ini").readText())
            assertEquals("<?php echo 1;", File(staging, "var/www/index.php").readText())
            assertEquals("new-rootfs-default", File(staging, "etc/nginx/http.d/new-default.conf").readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 升级前停服脚本优雅停止PostgreSQL与MariaDB() {
        val script = ContainerProvision.stopRuntimeServicesScript()
        assertTrue(script.contains("-m fast -w -t 15 stop"))
        assertTrue(script.contains("postmaster.pid"))
        assertTrue(script.contains("mariadb-admin"))
        assertTrue(script.contains("shutdown"))
        assertTrue(script.contains("wizard-services-stopped"))
    }

    @Test
    fun 备份后内容变化可被校验发现() {
        val base = tempDir("verify")
        try {
            val old = File(base, "old")
            val staging = File(base, "staging")
            old.write("var/lib/wizard/pgdata/PG_VERSION", "19\n")
            old.write("var/lib/wizard/pgdata/data.bin", "original")
            RootfsUpgrade.preserveData(old, staging)

            File(staging, "var/lib/wizard/pgdata/data.bin").writeText("modified")
            val error = assertThrows(RootfsUpgrade.UpgradeException::class.java) {
                RootfsUpgrade.verifyCopy(
                    File(old, RootfsUpgrade.DATA_DIR),
                    File(staging, RootfsUpgrade.DATA_DIR),
                )
            }
            assertTrue(error.message.orEmpty().contains("内容不一致"))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 缺少文件可被校验发现() {
        val base = tempDir("missing")
        try {
            val old = File(base, "old")
            val staging = File(base, "staging")
            old.write("var/lib/wizard/pgdata/PG_VERSION", "19\n")
            old.write("var/lib/wizard/pgdata/data.bin", "original")
            RootfsUpgrade.preserveData(old, staging)

            File(staging, "var/lib/wizard/pgdata/data.bin").delete()
            val error = assertThrows(RootfsUpgrade.UpgradeException::class.java) {
                RootfsUpgrade.verifyCopy(
                    File(old, RootfsUpgrade.DATA_DIR),
                    File(staging, RootfsUpgrade.DATA_DIR),
                )
            }
            assertTrue(error.message.orEmpty().contains("缺少"))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 数据目录为空时无需备份文件() {
        val base = tempDir("empty")
        try {
            val old = File(base, "old").apply { mkdirs() }
            val staging = File(base, "staging").apply { mkdirs() }
            val stats = RootfsUpgrade.preserveData(old, staging)
            assertEquals(0, stats.files)
            assertFalse(staging.exists() && File(staging, RootfsUpgrade.DATA_DIR).exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 主版本不一致时取消升级并保留原数据() {
        val base = tempDir("pgver")
        try {
            val old = File(base, "old")
            old.write("var/lib/wizard/pgdata/PG_VERSION", "17\n")
            val message = RootfsUpgrade.pgVersionError(old, 19)
            assertTrue(message.orEmpty().contains("PostgreSQL 17"))
            assertTrue(message.orEmpty().contains("内置 PostgreSQL 19"))
            assertNull(RootfsUpgrade.pgVersionError(old, 17))
            assertNull(RootfsUpgrade.pgVersionError(File(base, "fresh"), 19))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 预置状态同时校验表结构与环境版本() {
        val base = tempDir("marker")
        try {
            val rootfs = File(base, "rootfs")
            rootfs.write("var/lib/wizard/.provisioned", "5\n")
            assertFalse(ContainerProvision.isProvisioned(rootfs, "1.0.0"))
            rootfs.write("var/lib/wizard/.runtime", "1.0.0\n")
            assertTrue(ContainerProvision.isProvisioned(rootfs, "1.0.0"))
            assertFalse(ContainerProvision.isProvisioned(rootfs, "1.0.1"))
            rootfs.write("var/lib/wizard/.provisioned", "3\n")
            assertFalse(ContainerProvision.isProvisioned(rootfs, "1.0.0"))
            val status = ContainerProvision.provisionStatus(rootfs, "1.0.0")
            assertTrue(status.contains("schema=3"))
            assertTrue(status.contains("环境记录=1.0.0"))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 宿主rootfs补齐运行时用户条目且幂等() {
        val base = tempDir("user")
        try {
            val rootfs = File(base, "rootfs")
            val uid = 10447
            assertTrue(ContainerProvision.ensureContainerUser(rootfs, uid))
            assertTrue(ContainerProvision.hasContainerUser(rootfs, uid))
            val passwd = File(rootfs, "etc/passwd")
            val group = File(rootfs, "etc/group")
            assertEquals(1, passwd.readLines().count { it.startsWith("wizard:x:$uid:") })
            assertEquals(1, group.readLines().count { it.startsWith("wizard:x:$uid:") })

            assertTrue(ContainerProvision.ensureContainerUser(rootfs, uid))
            assertEquals(1, passwd.readLines().count { it.startsWith("wizard:x:$uid:") })
            assertEquals(1, group.readLines().count { it.startsWith("wizard:x:$uid:") })
            assertTrue(File(rootfs, "var/lib/wizard/pgdata").isDirectory)
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 容器准备脚本补齐用户归属与目录权限() {
        val uid = 10447
        val setup = ContainerProvision.userSetupScript(uid)
        assertTrue(setup.contains("grep -q \":x:$uid:\" /etc/passwd"))
        assertTrue(setup.contains("grep -q \":x:$uid:\" /etc/group"))
        assertTrue(setup.contains("chown $uid:$uid /var/lib/wizard"))
        assertTrue(!setup.contains("chown -R"))
        assertTrue(setup.contains("[wizard] 容器用户与目录准备完成"))
        assertTrue(setup.contains("chmod 700 \"/var/lib/wizard/pgdata\""))

        val packageScript = ContainerProvision.packageScript(uid)
        assertTrue(packageScript.contains(setup))
        assertTrue(packageScript.contains("postgresql19"))
    }

    @Test
    fun 数据库初始化依赖共享内存兼容库并还原原始postgres() {
        val script = ContainerProvision.databaseInitScript("1.0.0")
        assertFalse(script.contains("postgres.wrap"))
        assertFalse(script.contains("exec /usr/libexec/postgresql/postgres.real"))
        assertFalse(script.contains("-c shared_memory_type=mmap"))
        assertTrue(script.contains("mv \"\$PG_BIN/postgres.real\" \"\$PG_BIN/postgres\""))
        assertTrue(script.contains("LD_PRELOAD=\"/usr/lib/libwizard_shm.so"))
        assertTrue(ContainerProvision.memoryServerCommand().contains("LD_PRELOAD=\"/usr/lib/libwizard_shm.so"))
    }

    @Test
    fun 共享内存兼容库复制到容器库目录() {
        val base = tempDir("shim")
        try {
            val rootfs = File(base, "rootfs")
            val source = File(base, "libriolu_shm.so")
            source.writeBytes(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))

            assertTrue(ContainerProvision.installShim(rootfs, source))
            val target = File(rootfs, "usr/lib/libwizard_shm.so")
            assertTrue(target.isFile)
            assertEquals(source.readBytes().toList(), target.readBytes().toList())
            assertTrue(target.canRead())
            assertTrue(target.canExecute())

            assertFalse(ContainerProvision.installShim(rootfs, File(base, "missing.so")))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 内置组件缺失时给出具体文件() {
        val base = tempDir("components")
        try {
            val rootfs = File(base, "rootfs")
            val missing = ContainerProvision.missingBundledComponents(rootfs)
            assertTrue(missing.contains("/usr/libexec/postgresql/postgres"))
            assertTrue(missing.contains("/usr/share/postgresql19/extension/vector.control"))
            assertFalse(ContainerProvision.hasPostgresRuntime(rootfs))

            listOf(
                "usr/libexec/postgresql/postgres",
                "usr/libexec/postgresql/initdb",
                "usr/libexec/postgresql/pg_ctl",
                "usr/libexec/postgresql/psql",
                "usr/lib/postgresql19/vector.so",
                "usr/share/postgresql19/extension/vector.control",
            ).forEach { path -> rootfs.write(path, "stub") }
            assertTrue(ContainerProvision.missingBundledComponents(rootfs).isEmpty())
            assertTrue(ContainerProvision.hasPostgresRuntime(rootfs))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 旧品牌数据目录与容器用户迁移到wizard() {
        val base = tempDir("legacy-data")
        try {
            val rootfs = File(base, "rootfs")
            val uid = 10447
            rootfs.write("var/lib/riolu/pgdata/PG_VERSION", "19\n")
            rootfs.write("var/lib/riolu/.provisioned", "4\n")
            rootfs.write("etc/passwd", "root:x:0:0:root:/root:/bin/sh\nriolu:x:$uid:$uid:Riolu:/root:/bin/sh\n")
            rootfs.write("etc/group", "root:x:0:\nriolu:x:$uid:\n")
            File(rootfs, "var/lib/wizard").mkdirs()

            assertTrue(ContainerProvision.ensureContainerUser(rootfs, uid))
            assertFalse(File(rootfs, "var/lib/riolu").exists())
            assertEquals("19", File(rootfs, "var/lib/wizard/pgdata/PG_VERSION").readText().trim())
            assertEquals("4", File(rootfs, "var/lib/wizard/.provisioned").readText().trim())
            assertTrue(File(rootfs, "var/lib/wizard/skills").isDirectory)
            val passwd = File(rootfs, "etc/passwd").readLines()
            assertEquals(1, passwd.count { it.startsWith("wizard:x:$uid:") })
            assertEquals(0, passwd.count { it.startsWith("riolu:x:$uid:") })
            assertEquals(0, File(rootfs, "etc/group").readLines().count { it.startsWith("riolu:") })
            assertEquals(19, RootfsUpgrade.pgVersion(rootfs))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun rootfs升级时把旧品牌数据复制到wizard目录() {
        val base = tempDir("legacy-preserve")
        try {
            val old = File(base, "old").apply { mkdirs() }
            val staging = File(base, "staging").apply { mkdirs() }
            // 新 rootfs 可能自带空的 /var/lib/wizard，不应因此忽略旧目录里的数据
            File(old, "var/lib/wizard").mkdirs()
            old.write("var/lib/riolu/pgdata/PG_VERSION", "19\n")
            old.write("var/lib/riolu/skills/demo/SKILL.md", "demo")

            val stats = RootfsUpgrade.preserveData(old, staging)
            assertEquals(2, stats.files)
            assertEquals("19", File(staging, "var/lib/wizard/pgdata/PG_VERSION").readText().trim())
            assertEquals("demo", File(staging, "var/lib/wizard/skills/demo/SKILL.md").readText())
            assertEquals(19, RootfsUpgrade.pgVersion(old))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun 数据库迁移脚本重命名旧品牌数据库与表并保留数据() {
        val script = ContainerProvision.databaseInitScript("1.0.0")
        assertTrue(script.contains("ALTER DATABASE riolu_memory RENAME TO wizard_memory"))
        assertTrue(script.contains("ALTER TABLE public.riolu_memories RENAME TO wizard_memories"))
        assertTrue(script.contains("ALTER TABLE public.riolu_memory_promotions RENAME TO wizard_memory_promotions"))
        assertTrue(script.contains("wizard_memory_promotions_status_idx"))
        assertTrue(script.contains("echo \"5\" >"))
    }
}