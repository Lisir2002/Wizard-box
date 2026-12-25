package com.wizard.wmb.vpn

import com.wizard.wmb.BuildConfig
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 从仓库拉取内核版本清单。
 *
 * 清单是仓库里的一个静态文件，不走接口，没有调用频率限制；
 * 每次检查都带时间戳，避免拿到缓存里的旧清单。
 * 清单原文与旁路双签信封（<清单 URL>.envelope.json）同线路下载，
 * 内置公钥验证 Ed25519 + ML-DSA-44 通过才解析使用；信封尚未发布的旧清单
 * 回退校验旧版 `<清单 URL>.sig`。验签不过该线路判失败，全部失败则 latest() 失败回退。
 */
object KernelUpdater {

    private const val TAG = "KernelUpdater"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        // 只允许 https 内部跳转，禁止被重定向降级到明文
        .followSslRedirects(false)
        .build()

    /** 最新发布包；全部线路都拿不到时返回失败原因 */
    suspend fun latest(): Result<KernelPackage> = withContext(Dispatchers.IO) {
        val sources = GithubMirror.ordered(KernelManifest.manifestCandidates())
        var failure: Throwable = IOException("无法连接内核仓库")
        for (base in sources) {
            val result = runCatching {
                val raw = fetchVerified(base)
                KernelPackage.fromJson(String(raw, Charsets.UTF_8))
                    ?: throw IOException("清单内容不完整")
            }
            result.onSuccess { pkg ->
                WizardLogger.i(TAG, "清单可用：${pkg.tag}（${GithubMirror.label(base)}）")
                return@withContext Result.success(pkg)
            }
            failure = result.exceptionOrNull() ?: failure
            WizardLogger.w(TAG, "线路失败：${GithubMirror.label(base)}，${failure.message}")
        }
        WizardLogger.w(TAG, "清单获取失败：${failure.message}")
        Result.failure(IOException("连不上内核仓库，已试过 ${sources.size} 条线路"))
    }

    /**
     * 同线路下载清单原文与旁路签名，验签通过才返回原始字节。
     * 优先取双签信封；只有信封尚未发布（404）时才回退旧版 .sig。
     * 信封存在但验签失败直接判该线路不可信，不允许静默降级。
     */
    private fun fetchVerified(base: String): ByteArray {
        val stamp = System.currentTimeMillis()
        val raw = download("$base?t=$stamp", "清单")
        val allowLegacyFallback = ManifestVerifier.legacyFallbackAllowed(BuildConfig.VERSION_CODE)
        val envelopeText = downloadOptional("$base.envelope.json?t=$stamp", "签名信封")
            ?.toString(Charsets.UTF_8)
        if (envelopeText == null && !allowLegacyFallback) {
            WizardLogger.w(TAG, "清单缺少双签信封，当前版本已强制双签：$base")
            throw IOException("清单缺少双签信封，当前版本已强制双签")
        }
        val legacySig = if (envelopeText == null) {
            download("$base.sig?t=$stamp", "签名文件").toString(Charsets.UTF_8)
        } else {
            null
        }
        if (!ManifestVerifier.verifyManifest(
                raw,
                envelopeText,
                legacySig,
                ManifestDomain.KERNEL,
                allowLegacyFallback,
            )
        ) {
            WizardLogger.w(TAG, "清单验签失败，拒绝使用：$base")
            throw IOException("清单验签失败，已拒绝使用")
        }
        return raw
    }

    /** 下载原始字节；HTTP 非 2xx 或空响应都算失败 */
    private fun download(url: String, label: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("${label}返回 HTTP ${response.code}")
            return response.body?.bytes() ?: throw IOException("${label}为空")
        }
    }

    /** 可选资源（双签信封）：只有 404 表示尚未发布，其它失败仍按网络错误处理 */
    private fun downloadOptional(url: String, label: String): ByteArray? {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("${label}返回 HTTP ${response.code}")
            return response.body?.bytes() ?: throw IOException("${label}为空")
        }
    }
}
