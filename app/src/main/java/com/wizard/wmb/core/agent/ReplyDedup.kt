package com.wizard.wmb.core.agent

/**
 * 最终答复与中间回复的重复判定。
 * 仅用于展示层去重：当模型在工具调用前的中间回复里已经写出完整结论，收尾又原样重复时，
 * 折叠掉中间那段正文，只保留正式回复；不改写或丢弃正式回复内容。
 */
object ReplyDedup {
    private val STRIP = Regex("""[\s#*`>|_~\-—:：,，。.!！?？;；()（）\[\]【】]+""")

    private fun normalize(text: String): String =
        STRIP.replace(text.trim().lowercase(), "")

    /** 判断中间回复是否与正式回复表达同一段完整结论 */
    fun isDuplicateIntermediate(intermediate: String, finalReply: String): Boolean {
        val a = normalize(intermediate)
        val b = normalize(finalReply)
        if (a.length < 40 || b.length < 40) return false
        if (a == b) return true
        if (a.length >= 60 && b.contains(a)) return true
        if (b.length >= 60 && a.contains(b)) return true
        return jaccardBigrams(a, b) >= 0.72
    }

    private fun jaccardBigrams(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val setA = HashSet<String>(a.length)
        for (i in 0 until a.length - 1) setA += a.substring(i, i + 2)
        val setB = HashSet<String>(b.length)
        for (i in 0 until b.length - 1) setB += b.substring(i, i + 2)
        var common = 0
        for (gram in setA) if (gram in setB) common++
        val union = setA.size + setB.size - common
        return if (union <= 0) 0.0 else common.toDouble() / union.toDouble()
    }
}
