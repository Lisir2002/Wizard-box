package com.wizard.wmb.linux

/** 一条容器命令的执行结果：合并后的文本输出、退出码与是否被截断。 */
data class RunResult(
    val output: String,
    val exitCode: Int,
    val truncated: Boolean = false,
)
