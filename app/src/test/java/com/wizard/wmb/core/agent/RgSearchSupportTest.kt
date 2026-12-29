package com.wizard.wmb.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RgSearchSupportTest {

    @Test
    fun 基础参数原样透传并展开波浪线路径() {
        val built = RgSearchSupport.build("-n \"fun main\" ~/workspace/app") as RgSearchParse.Ready
        assertEquals(
            "rg --line-number --no-heading --with-filename --color never '-n' 'fun main' '/root/workspace/app'",
            built.command,
        )
    }

    @Test
    fun 允许末尾head管道并归一化命令() {
        val built = RgSearchSupport.build("-i foo src | head -30") as RgSearchParse.Ready
        assertTrue(built.command.contains("'-i' 'foo' 'src'"))
        assertTrue(built.command.endsWith("| head -n 30"))
        val nForm = RgSearchSupport.build("foo | head -n 5") as RgSearchParse.Ready
        assertTrue(nForm.command.endsWith("| head -n 5"))
        val bareHead = RgSearchSupport.build("foo | head") as RgSearchParse.Ready
        assertTrue(bareHead.command.endsWith("| head -n 10"))
    }

    @Test
    fun 其它管道命令一律拒绝() {
        assertEquals(RgSearchParse.InvalidPipe, RgSearchSupport.build("foo | grep bar"))
        assertEquals(RgSearchParse.InvalidPipe, RgSearchSupport.build("foo | sort"))
        assertEquals(RgSearchParse.InvalidPipe, RgSearchSupport.build("foo | head -c 100"))
        assertEquals(RgSearchParse.InvalidPipe, RgSearchSupport.build("foo | head -n x"))
        assertEquals(RgSearchParse.InvalidPipe, RgSearchSupport.build("foo |"))
        assertEquals(RgSearchParse.InvalidPipe, RgSearchSupport.build("| head"))
    }

    @Test
    fun 引号内的竖线是字面量而不是管道() {
        val built = RgSearchSupport.build("\"a|b\" src") as RgSearchParse.Ready
        assertFalse(built.command.contains("| head"))
        assertTrue(built.command.contains("'a|b'"))
    }

    @Test
    fun 未闭合引号与空参数分别报错() {
        assertEquals(RgSearchParse.UnterminatedQuote, RgSearchSupport.build("-n \"foo"))
        assertEquals(RgSearchParse.MissingArgs, RgSearchSupport.build("   "))
        assertTrue(RgSearchSupport.build("a".repeat(4_001)) is RgSearchParse.InvalidArgs)
    }

    @Test
    fun shell元字符会被单引号转义不会执行命令() {
        val built = RgSearchSupport.build("\"; rm -rf /\" src") as RgSearchParse.Ready
        assertTrue(built.command.contains("'; rm -rf /'"))
        assertFalse(built.command.contains(" ; rm"))
    }
}