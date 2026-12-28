package com.wizard.wmb.linux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BashArgvTest {

    @Test
    fun 非交互命令argv启用pipefail保证管道任一环节失败返回非零() {
        val argv = bashNonInteractiveArgv("echo hi")
        assertEquals(listOf("/bin/bash", "-o", "pipefail", "-lc", "echo hi"), argv)
        assertTrue(argv.contains("-o"))
        assertTrue(argv.contains("pipefail"))
    }
}
