package com.wizard.wmb.core.agent.multimodal

import com.wizard.wmb.core.model.AiToolRound
import com.wizard.wmb.core.model.ChatAttachment
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatRole

/** 一轮请求里图片的保留计划：哪些消息带原图、哪些历史消息退化为引用占位 */
data class HistoryMediaPlan(
    val keptByMessage: Map<String, List<EncodedMedia>>,
    /** 历史消息丢失图片后的占位说明，key 为消息 id；当前轮图片不进入此表 */
    val degradedNotes: Map<String, String>,
)

/**
 * 图片保留与历史退化策略。
 *
 * 不再限制单轮图片张数，也不按历史轮次裁掉已有图片：所有能编码的图片都随请求发送，追求效果最优。
 * 仍保留单张图片编码前的原始字节上限，由编码侧负责压缩与质量降级。
 */
object ImageBudget {

    /** 单张图片编码前的原始字节上限；超出由编码侧压缩或降级，这里只做预算判定 */
    const val MAX_RAW_BYTES_PER_IMAGE = 1_500_000

    /**
     * @param visionBlockedNote 当前模型已知不支持多模态看图时的统一说明；非空时不编码任何图片，
     *   每张历史图片只保留这条占位说明，避免再次把图片发给上游被拒
     */
    fun plan(
        history: List<ChatMessage>,
        visionBlockedNote: String? = null,
        encode: (ChatAttachment) -> EncodedMedia?,
    ): HistoryMediaPlan {
        val kept = linkedMapOf<String, List<EncodedMedia>>()
        val degraded = linkedMapOf<String, String>()
        history.forEach { message ->
            if (message.role != ChatRole.User) return@forEach
            val imageAttachments = message.attachments.filter {
                MediaClassifier.kindOf(it) == MediaKind.IMAGE
            }
            if (imageAttachments.isEmpty()) return@forEach
            if (!visionBlockedNote.isNullOrBlank()) {
                degraded[message.id] = visionBlockedNote
                return@forEach
            }
            val images = imageAttachments.mapNotNull { encode(it) }
            if (images.isNotEmpty()) {
                kept[message.id] = images
            } else {
                degraded[message.id] = degradedNote(message)
            }
        }
        return HistoryMediaPlan(keptByMessage = kept, degradedNotes = degraded)
    }

    private fun degradedNote(message: ChatMessage): String {
        val lines = message.attachments.map { attachment ->
            "[附件 " + attachment.id + "] " + attachment.originalName + "（" + attachment.mainType.ifBlank { "未知类型" } + "）已退化为引用；" +
                "可调用 attachment_inspect 查看元信息，attachment_extract 读取文本/产物，" +
                "image_slice 切分或裁剪局部，attachment_read 分段读取文本副本。"
        }
        return lines.joinToString("\n")
    }
}

/**
 * 工具结果图片的保留计划：普通图像全部保留，不做张数截断；
 * 带 [EncodedMedia.ephemeralKey] 的临时画面帧（如 ADB 屏幕流）只保留每个键最新一次工具结果里的帧，
 * 之前轮次的旧帧计入 [omittedByResult]，避免多步自动化后旧截图越堆越多撑爆上下文。
 */
data class ToolMediaPlan(
    val keptByResult: Map<String, List<EncodedMedia>>,
    val omittedByResult: Map<String, Int>,
) {
    fun keptFor(callId: String): List<EncodedMedia> = keptByResult[callId].orEmpty()

    fun omittedFor(callId: String): Int = omittedByResult[callId] ?: 0
}

/** 工具结果图片保留：普通图像全部进入多模态上下文；临时屏幕帧每个分组键只保留最新一次结果 */
object ToolMediaBudget {

    fun plan(rounds: List<AiToolRound>): ToolMediaPlan {
        val results = rounds.flatMap { it.results }
        // 同一临时键在时间顺序上最后一次出现的 tool callId
        val latestCallByKey = HashMap<String, String>()
        for (result in results) {
            for (image in result.media) {
                if (image.sendableAsImage && image.ephemeralKey.isNotEmpty()) {
                    latestCallByKey[image.ephemeralKey] = result.callId
                }
            }
        }
        val kept = linkedMapOf<String, List<EncodedMedia>>()
        val omitted = linkedMapOf<String, Int>()
        for (result in results) {
            val images = ArrayList<EncodedMedia>()
            var dropped = 0
            for (image in result.media) {
                if (!image.sendableAsImage) continue
                val key = image.ephemeralKey
                if (key.isNotEmpty() && latestCallByKey[key] != result.callId) {
                    dropped++
                    continue
                }
                images += image
            }
            if (images.isNotEmpty()) kept[result.callId] = kept[result.callId].orEmpty() + images
            if (dropped > 0) omitted[result.callId] = (omitted[result.callId] ?: 0) + dropped
        }
        return ToolMediaPlan(kept, omitted)
    }
}
