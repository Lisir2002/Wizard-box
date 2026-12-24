package com.wizard.wmb.core.agent.multimodal

import com.wizard.wmb.core.model.AiProvider
import java.util.concurrent.ConcurrentHashMap

/**
 * 当前对话所用模型的视觉（多模态看图）能力登记。
 *
 * 上游明确以“模型不支持图片/视觉”拒绝请求（[MediaErrorKind.UnsupportedMedia]）时，
 * 把「供应商 + 模型」记为不支持看图：
 * - 图片相关工具（image_slice、video_frames、attachment_inspect/attachment_extract 的图片分支）
 *   在真正执行前直接返回统一拒绝说明，不改用 OCR 兜底；
 * - 会话编排把拒绝升级为直接展示给用户的错误提示，并停止为图片附件编码请求内容；
 * - 同一模型带图请求成功后解除标记。
 *
 * 状态只在当前进程内有效，不落盘；不同模型互不影响。
 */
object VisionSupport {

    /** 统一的用户提示前缀，界面与编排层据此识别“模型不支持多模态看图” */
    const val REFUSAL_PREFIX = "当前模型不支持多模态看图"

    data class Target(
        val providerId: String,
        val providerName: String,
        val model: String,
    )

    private val unsupported = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var current: Target? = null

    private fun key(providerId: String, model: String): String =
        providerId.trim() + "\u0000" + model.trim()

    /** 发送请求前登记本轮使用的供应商与模型，工具据此判断当前模型能力 */
    fun setCurrent(provider: AiProvider, model: String) {
        current = Target(provider.id, provider.name, model.trim())
    }

    fun clearCurrent() {
        current = null
    }

    fun currentTarget(): Target? = current

    /** 上游拒绝图片请求或调用方明确得知模型无视觉能力时登记 */
    fun markUnsupported(providerId: String, model: String) {
        if (providerId.isBlank() && model.isBlank()) return
        unsupported += key(providerId, model)
    }

    /** 带图请求成功后解除标记，避免供应商更换模型能力配置后一直被拦截 */
    fun markSupported(providerId: String, model: String) {
        unsupported -= key(providerId, model)
    }

    fun isUnsupported(providerId: String, model: String): Boolean =
        key(providerId, model) in unsupported

    fun isCurrentUnsupported(): Boolean {
        val target = current ?: return false
        return isUnsupported(target.providerId, target.model)
    }

    private fun label(providerName: String, model: String): String {
        val provider = providerName.trim()
        val modelName = model.trim().ifBlank { "未指定模型" }
        return if (provider.isEmpty()) "「$modelName」" else "「$provider / $modelName」"
    }

    /**
     * 直接展示给用户的完整提示。
     *
     * 明确说明不采用 OCR 兜底，避免模型或界面暗示“还能识别文字”。
     */
    fun userMessage(providerName: String, model: String, upstreamReason: String = ""): String {
        val reason = upstreamReason.trim().replace(Regex("\\s+"), " ").take(160)
        return buildString {
            append(REFUSAL_PREFIX).append("：").append(label(providerName, model)).append(" 无法接收图片内容")
            if (reason.isNotEmpty()) append("（上游原因：").append(reason).append("）")
            append("。请在「设置 → AI 供应商」切换到支持视觉（多模态）的模型后再查看图片；本次不会改用 OCR 识别图片。")
        }
    }

    /** 当前模型已知不支持看图时，图片工具直接返回的拒绝说明；模型未被判定为不支持时返回 null */
    fun currentToolRefusal(): String? {
        val target = current ?: return null
        if (!isUnsupported(target.providerId, target.model)) return null
        return userMessage(target.providerName, target.model) + "请把这条原因直接告诉用户。"
    }

    fun isRefusal(text: String): Boolean = text.startsWith(REFUSAL_PREFIX)

    /** 仅用于单测清理全局状态 */
    fun reset() {
        unsupported.clear()
        current = null
    }
}