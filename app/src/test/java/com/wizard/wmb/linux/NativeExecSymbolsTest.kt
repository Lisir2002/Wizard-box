package com.wizard.wmb.linux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NativeExecSymbolsTest {

    private fun cppFile(name: String): File {
        val local = File("src/main/cpp/$name")
        return if (local.isFile) local else File("app/src/main/cpp/$name")
    }

    @Test
    fun 原生导出符号与重命名后的包名一致() {
        val exec = cppFile("exec.c").readText()
        val sandbox = cppFile("sandbox.c").readText()
        val workdir = cppFile("workdir.c").readText()
        val all = exec + sandbox + workdir
        assertFalse("不应残留旧包名 JNI 符号", all.contains("Java_com_riolu_"))
        listOf("spawn", "write", "read", "waitFor", "signal", "resize", "closeFd").forEach { name ->
            assertTrue("缺少 NativeExec.$name 的 JNI 导出", exec.contains("Java_com_wizard_wmb_linux_NativeExec_$name"))
        }
        assertTrue(sandbox.contains("Java_com_wizard_wmb_linux_NativeExec_installChildSandbox"))
        assertTrue(sandbox.contains("Java_com_wizard_wmb_linux_NativeExec_protectHostProcess"))
        listOf("nativeSet", "nativeRedirect", "nativeRestore", "nativeInspectFd").forEach { name ->
            assertTrue("缺少 NativeWorkDir.$name 的 JNI 导出", workdir.contains("Java_com_wizard_wmb_vpn_NativeWorkDir_$name"))
        }
    }
}
