package com.wizard.wmb.core.agent

/**
 * 普通 `shell` 工具的输出清洗（非破坏性）。
 *
 * 与 `ApkOutputSupport.stripControlCodes`（专为 apk 进度条逐行 trim、删空行、删纯数字/纯进度字符行）不同，
 * shell 命令输出可能是 `42`、`---`、Python 缩进代码或含空行的日志，绝不能删行或抹掉缩进。
 * 这里只去 ANSI CSI/OSC 序列与 NUL 等不可见控制字符、规范换行与 `\r` 覆盖段，最后整体 trim 一次。
 */
object ShellOutputSupport {

    private val ANSI_CSI = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val ANSI_OSC = Regex("\\u001B\\][^\\u0007\\u001B]*(\\u0007|\\u001B\\\\)")
    private val ANSI_OTHER = Regex("\\u001B[@-Z\\-_]")

    fun cleanShellOutput(raw: String): String {
        if (raw.isEmpty()) return ""
        val noEscapes = ANSI_OTHER.replace(ANSI_OSC.replace(ANSI_CSI.replace(raw, ""), ""), "")
        val normalizedCr = noEscapes.replace("\r\n", "\n")
        return normalizedCr.split('\n').asSequence()
            .map { line -> if ('\r' in line) line.substringAfterLast('\r') else line }
            .joinToString("\n") { line ->
                line.filter { ch ->
                    ch == '\n' || ch == '\t' || (ch.code >= 32 && ch.code != 127)
                }
            }
            .trim()
    }
}
