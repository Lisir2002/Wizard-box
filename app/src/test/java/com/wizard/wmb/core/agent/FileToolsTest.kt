package com.wizard.wmb.core.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileToolsTest {

    @Test
    fun 新文件工具命令构造符合容器环境() {
        val read = ContainerFiles.readRangeCommand("/root/a b.txt", 101, 300)
        assertTrue(read.contains("__WIZARD_TOTAL__"))
        assertTrue(read.contains("sed -n '101,300p'"))
        assertTrue(read.contains("'/root/a b.txt'"))
        val find = ContainerFiles.findStatCommand("/root", 5, "file", includeHidden = false)
        assertTrue(find.contains("-name .git"))
        assertTrue(find.contains("-name node_modules"))
        assertTrue(find.contains("-name '.*'"))
        assertTrue(find.contains("-type f"))
        val findHidden = ContainerFiles.findStatCommand("/root", 5, "any", includeHidden = true)
        assertFalse(findHidden.contains("-name '.*'"))
        val stat = ContainerFiles.statCommand("/root/a.txt")
        assertTrue(stat.contains("%F|%s|%Y|%a|%N"))
        val chmod = ContainerFiles.chmodCommand("/root/run.sh", "755", recursive = true)
        assertTrue(chmod.contains("/bin/chmod -R -- '755' '/root/run.sh'"))
        val patchRead = ContainerFiles.patchReadCommand("/root/a.kt")
        assertTrue(patchRead.contains(ContainerFiles.PATCH_MAX_BYTES.toString()))
    }

    @Test
    fun 校验权限模式白名单() {
        assertTrue(ContainerFiles.isValidChmodMode("755"))
        assertTrue(ContainerFiles.isValidChmodMode("0644"))
        assertTrue(ContainerFiles.isValidChmodMode("u+x"))
        assertTrue(ContainerFiles.isValidChmodMode("+x"))
        assertTrue(ContainerFiles.isValidChmodMode("u=rw,go=r"))
        assertFalse(ContainerFiles.isValidChmodMode(""))
        assertFalse(ContainerFiles.isValidChmodMode("999"))
        assertFalse(ContainerFiles.isValidChmodMode("755; rm -rf /"))
        assertFalse(ContainerFiles.isValidChmodMode("u+x\n"))
    }
}
