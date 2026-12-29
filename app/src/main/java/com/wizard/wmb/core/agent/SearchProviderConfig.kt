package com.wizard.wmb.core.agent

/**
 * 搜索服务的本机配置：网页搜索固定使用公开免密钥的 Parallel 搜索通道。
 *
 * 旧版本保存的 bing/GitHub/抖音/外部服务配置在读取时统一归一化为 auto，
 * 不再保留主搜索源切换，也不需要用户填写任何 API Key。
 */
data class SearchProviderConfig(
    val primary: String = PRIMARY_AUTO,
) {
    fun normalized(): SearchProviderConfig = copy(primary = normalizePrimary(primary))

    fun primaryLabel(): String = labelOf(normalizePrimary(primary))

    companion object {
        const val PRIMARY_AUTO = "auto"

        /** 兼容旧版本存储值，仅用于归一化历史配置 */
        const val PRIMARY_BING = "bing"
        const val PRIMARY_GITHUB = "github"
        const val PRIMARY_DOUYIN = "douyin"

        val PRIMARY_OPTIONS = listOf(PRIMARY_AUTO)

        fun normalizePrimary(raw: String): String = PRIMARY_AUTO

        fun labelOf(provider: String): String = "Parallel（免密钥）"
    }
}
