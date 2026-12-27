package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class ShellOutputSupportTest {

    @Test
    fun 纯数字与分隔线输出不被删行() {
        assertEquals("42", ShellOutputSupport.cleanShellOutput("42\n"))
        assertEquals("0", ShellOutputSupport.cleanShellOutput("0\r\n"))
        assertEquals("---", ShellOutputSupport.cleanShellOutput("---\n"))
    }

    @Test
    fun Python缩进与空行完整保留() {
        val raw = "def foo():\n    if True:\n        print(1)\n\n    return 2\n\n"
        val expected = "def foo():\n    if True:\n        print(1)\n\n    return 2"
        assertEquals(expected, ShellOutputSupport.cleanShellOutput(raw))
    }

    @Test
    fun ANSI颜色码与NUL剔除且CR覆盖取最后一段() {
        val raw = "\u001B[32mOK\u001B[0m 100%\u0000\r100% done\r\n"
        assertEquals("100% done", ShellOutputSupport.cleanShellOutput(raw))
        val plain = ShellOutputSupport.cleanShellOutput("abc\u001B[2K\u0000\ndef\n")
        assertEquals("abc\ndef", plain)
    }
}
