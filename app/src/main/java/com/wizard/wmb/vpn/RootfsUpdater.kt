package com.wizard.wmb.vpn

import com.wizard.wmb.BuildConfig
import com.wizard.wmb.linux.RootfsManifest
import com.wizard.wmb.linux.parseRootfsManifest
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 从仓库拉取 Linux 环境（QEMU 系统镜像）的最新版本清单。
 *
 * 与内核清单同一套签名与线路机制：仓库根目录静态文件 rootfs.json，
 * 双签信封（Ed25519 + ML-DSA-44）验签通过才解析；清单里的系统镜像
 * SHA-256 仍会在下载与写入系统盘时逐级校验。
 */
object RootfsUpdater {

    private const val TAG = "RootfsUpdater"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private val manifestUrls = listOf(
        "https://raw.githubusercontent.com/Lisir2002/Wizard-box/main/rootfs.json",
        "https://github.com/Lisir2002/Wizard-box/raw/main/rootfs.json",
    )

    /** 最新环境清单；全部线路都拿不到时返回失败原因 */
    suspend fun latest(): Result<RootfsManifest> = withContext(Dispatchers.IO) {
        val sources = GithubMirror.ordered(manifestUrls.flatMap { KernelManifest.candidates(it) })
        var failure: Throwable = IOException("无法连接环境仓库")
        for (base in sources) {
            val result = runCatching {
                val raw = fetchVerified(base)
                parseRootfsManifest(String(raw, Charsets.UTF_8))
                    ?: throw IOException("环境清单内容不完整")
            }
            result.onSuccess { manifest ->
                WizardLogger.i(TAG, "环境清单可用：${manifest.rootfsVersion}（${GithubMirror.label(base)}）")
                return@withContext Result.success(manifest)
            }
            failure = result.exceptionOrNull() ?: failure
            WizardLogger.w(TAG, "环境清单线路失败：${GithubMirror.label(base)}，${failure.message}")
        }
        WizardLogger.w(TAG, "环境清单获取失败：${failure.message}")
        Result.failure(IOException("连不上环境仓库，已试过 ${sources.size} 条线路"))
    }

    private fun fetchVerified(base: String): ByteArray {
        val stamp = System.currentTimeMillis()
        val raw = download("$base?t=$stamp", "环境清单")
        val allowLegacyFallback = ManifestVerifier.legacyFallbackAllowed(BuildConfig.VERSION_CODE)
        val envelopeText = downloadOptional("$base.envelope.json?t=$stamp", "签名信封")
            ?.toString(Charsets.UTF_8)
        if (envelopeText == null && !allowLegacyFallback) {
            throw IOException("环境清单缺少双签信封，当前版本已强制双签")
        }
        val legacySig = if (envelopeText == null) {
            download("$base.sig?t=$stamp", "签名文件").toString(Charsets.UTF_8)
        } else {
            null
        }
        if (!ManifestVerifier.verifyManifest(raw, envelopeText, legacySig, ManifestDomain.ROOTFS, allowLegacyFallback)) {
            throw IOException("环境清单验签失败，已拒绝使用")
        }
        return raw
    }

    private fun download(url: String, label: String): ByteArray {
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("${label}返回 HTTP ${response.code}")
            return response.body?.bytes() ?: throw IOException("${label}为空")
        }
    }

    private fun downloadOptional(url: String, label: String): ByteArray? {
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("${label}返回 HTTP ${response.code}")
            return response.body?.bytes() ?: throw IOException("${label}为空")
        }
    }

    /** 语义版本比较：1.10.0 > 1.9.2；只比较数字段，非数字段按字典序 */
    fun compareVersions(a: String, b: String): Int {
        val left = a.trim().removePrefix("v").removePrefix("V").split('.', '-', '+')
        val right = b.trim().removePrefix("v").removePrefix("V").split('.', '-', '+')
        for (index in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrNull(index).orEmpty()
            val r = right.getOrNull(index).orEmpty()
            val ln = l.toLongOrNull()
            val rn = r.toLongOrNull()
            val diff = when {
                ln != null && rn != null -> ln.compareTo(rn)
                else -> l.compareTo(r)
            }
            if (diff != 0) return if (diff > 0) 1 else -1
        }
        return 0
    }
}
