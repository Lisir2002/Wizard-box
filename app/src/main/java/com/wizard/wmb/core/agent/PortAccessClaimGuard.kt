package com.wizard.wmb.core.agent

/**
 * 最终答复里的端口访问结论守卫。
 *
 * 应用会通过 QMP hostfwd 自动把虚拟机内所有 TCP 监听端口映射到手机本机 127.0.0.1；
 * 模型若仍沿用旧结论、要求用户在宿主机配置 hostfwd/改 QEMU 启动参数，会把用户带去做无效操作。
 * 这里识别这类过时断言，由对话循环拦截并要求模型基于真实映射结果重写回复。
 */
object PortAccessClaimGuard {

    private val PATTERNS = listOf(
        // “手机访问仍需宿主机配置 hostfwd”“需要在宿主机做端口转发”
        Regex(
            """(?:仍|还是|依然)?(?:需要|需|必须|只能)[^。\n]{0,14}(?:宿主机|宿主)[^。\n]{0,16}(?:hostfwd|端口转发|端口映射|配置|操作)""",
            RegexOption.IGNORE_CASE,
        ),
        // “宿主机配置 hostfwd 后手机才能访问”
        Regex(
            """(?:宿主机|宿主)[^。\n]{0,12}(?:配置|设置|添加|开启|做)[^。\n]{0,12}(?:hostfwd|端口转发|端口映射)""",
            RegexOption.IGNORE_CASE,
        ),
        // “那一步在虚拟机内部无法完成”
        Regex("""虚拟机(?:内部|里|内)?[^。\n]{0,8}(?:无法|不能|没法)[^。\n]{0,10}(?:完成|配置|设置|做)"""),
        // “手机访问需要你在宿主机操作/手动转发”
        Regex(
            """(?:手机访问|手机打开|外部访问|预览地址)[^。\n]{0,12}(?:仍|需要|需|必须|只能|要)[^。\n]{0,16}(?:宿主机|手动|用户)""",
        ),
        // “需要用户配置 QEMU hostfwd”“QEMU 启动参数添加 hostfwd”
        Regex(
            """(?:改|修改|配置|设置|添加|加|加入)[^。\n]{0,12}(?:QEMU|启动参数|hostfwd)[^。\n]{0,16}(?:hostfwd|端口转发|端口映射)?""",
            RegexOption.IGNORE_CASE,
        ),
        // 直接用 hostfwd 启动参数教程口吻要求用户操作
        Regex(
            """(?:启动参数|QEMU)[^。\n]{0,12}(?:加|添加|加入|配置|修改)[^。\n]{0,16}hostfwd""",
            RegexOption.IGNORE_CASE,
        ),
    )

    private val NEGATED_PREFIX = Regex(
        """(?:无需|不需要|不需|不用|不必|不要|别|已自动|自动映射|已经自动)[^，,。；;\n]{0,16}$""",
        RegexOption.IGNORE_CASE,
    )

    private val CODE_FENCE = Regex("""```[\s\S]*?```""")

    /** 回复是否仍在声称需要用户/宿主机手动配置 hostfwd 或 QEMU 端口转发 */
    fun claimsManualHostfwd(reply: String): Boolean {
        val text = CODE_FENCE.replace(reply, "\n")
        val sentences = text.split(Regex("""[。！？!\n]+""")).map { it.trim() }.filter { it.isNotEmpty() }
        for (sentence in sentences) {
            if (isExplicitlyDenied(sentence)) continue
            for (pattern in PATTERNS) {
                val match = pattern.find(sentence) ?: continue
                val prefix = sentence.substring(0, match.range.first)
                if (NEGATED_PREFIX.containsMatchIn(prefix)) continue
                return true
            }
        }
        return false
    }

    /** “无需宿主机配置 hostfwd”这类明确否定不是过时断言；含“仍需/但是”时仍按肯定处理 */
    private fun isExplicitlyDenied(sentence: String): Boolean {
        val denied = Regex(
            """(?:无需|不需要|不需|不用|不必|不要)[^，,。；;\n]{0,16}(?:宿主机|hostfwd|端口转发|端口映射|QEMU)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(sentence)
        if (!denied) return false
        return !Regex("""(?:但是|但|仍|还是|依然)[^，,。；;\n]{0,10}(?:需要|需|要)""").containsMatchIn(sentence)
    }
}
