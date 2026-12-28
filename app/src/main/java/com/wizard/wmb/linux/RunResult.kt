package com.wizard.wmb.linux

/** 极速模式命令执行结果：合并后的文本输出与退出码。 */
data class RunResult(
    val output: String,
    val exitCode: Int,
    /** 输出超过会话捕获上限，[output] 末尾只保留了截断提示 */
    val truncated: Boolean = false,
)
