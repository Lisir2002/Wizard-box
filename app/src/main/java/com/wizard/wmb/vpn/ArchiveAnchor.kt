package com.wizard.wmb.vpn

import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bouncycastle.crypto.params.SLHDSAParameters
import org.bouncycastle.crypto.params.SLHDSAPublicKeyParameters
import org.bouncycastle.crypto.signers.SLHDSASigner
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 归档锚点里的一条密钥声明。 */
data class ArchiveAnchorKey(
    val alg: String,
    val keyId: String,
    val publicKeyBase64: String,
)

/** `archive-anchor.json` 的已解析内容；只承载长期信任与迁移元数据，不参与日常清单验签。 */
data class ArchiveAnchor(
    val format: String,
    val epoch: Int,
    val issuedAt: String,
    val keys: List<ArchiveAnchorKey>,
    val revokedKeyIds: List<String>,
)

/** 阶段 3 分层锚点的协议常量与规范化消息。 */
object ArchiveAnchorSpec {
    const val FORMAT = "wmb-archive-anchor-v1"
    const val ENVELOPE_FORMAT = "wmb-anchor-envelope-v1"
    const val DOMAIN = "archive"
    const val FILE_NAME = "archive-anchor.json"
    const val MESSAGE_PREFIX = "WMB-ARCHIVE-ANCHOR-V1"

    const val ALG_ED25519 = "ed25519"
    const val ALG_ML_DSA_44 = "ml-dsa-44"
    const val ALG_SLH_DSA_SHA2_192S = "slh-dsa-sha2-192s"

    const val SLH_KEY_ID = "wmb-slhdsa192s-2026-12-25"

    /** 48 字节裸公钥；私钥只在发布机 keys/archive_slhdsa192s.pem。 */
    const val SLH_PUBLIC_KEY_BASE64: String =
        "CZzgu8gVWLGml7EDeXF9a8thckBHiqwlDzlq/QmchTs+3rWp4vKuZvCZ+NzzZgVG"

    const val SLH_PUBLIC_KEY_BYTES = 48
    const val SLH_SIGNATURE_BYTES = 16_224

    val SUPPORTED_ALGORITHMS: Set<String> = setOf(
        ALG_ED25519,
        ALG_ML_DSA_44,
        ALG_SLH_DSA_SHA2_192S,
    )

    fun expectedPublicKeyBytes(alg: String): Int? = when (alg) {
        ALG_ED25519 -> 32
        ALG_ML_DSA_44 -> 1_312
        ALG_SLH_DSA_SHA2_192S -> SLH_PUBLIC_KEY_BYTES
        else -> null
    }

    fun canonicalMessage(anchorSha256Hex: String): ByteArray =
        "$MESSAGE_PREFIX\n$DOMAIN\n$FILE_NAME\n$anchorSha256Hex\n".toByteArray(Charsets.UTF_8)

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val digits = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xff
            out[i * 2] = digits[value ushr 4]
            out[i * 2 + 1] = digits[value and 0x0f]
        }
        return String(out)
    }
}

/**
 * 归档锚点三签验签与内容校验。
 *
 * 算法集合固定为 Ed25519 + ML-DSA-44 + SLH-DSA-SHA2-192s，缺一、重复或未知算法都失败；
 * 签名消息为 `WMB-ARCHIVE-ANCHOR-V1\narchive\narchive-anchor.json\n<sha256>\n`。
 * 哈希签名只用于这一份低频锚点，不进入日常清单信封。
 */
object ArchiveAnchorVerifier {

    private const val TAG = "ArchiveAnchor"

    private data class AnchorSignature(
        val alg: String,
        val keyId: String,
        val bytes: ByteArray,
    )

    private data class AnchorEnvelope(
        val payloadDomain: String,
        val payloadFile: String,
        val payloadSha256: String,
        val signatures: Map<String, AnchorSignature>,
    )

    /** 校验三签并解析锚点正文；任意一步失败返回 null。 */
    fun verifyAndParse(originalBytes: ByteArray, envelopeText: String): ArchiveAnchor? {
        val envelope = parseEnvelope(envelopeText)
        if (envelope == null) {
            WizardLogger.w(TAG, "归档锚点信封格式非法，拒绝信任")
            return null
        }
        if (envelope.payloadDomain != ArchiveAnchorSpec.DOMAIN ||
            envelope.payloadFile != ArchiveAnchorSpec.FILE_NAME
        ) {
            WizardLogger.w(
                TAG,
                "归档锚点域不匹配：期望 ${ArchiveAnchorSpec.DOMAIN}/${ArchiveAnchorSpec.FILE_NAME}，" +
                    "实际 ${envelope.payloadDomain}/${envelope.payloadFile}",
            )
            return null
        }
        val actualSha = ArchiveAnchorSpec.sha256Hex(originalBytes)
        if (envelope.payloadSha256 != actualSha) {
            WizardLogger.w(TAG, "归档锚点摘要与原文不匹配，拒绝使用")
            return null
        }
        val signatures = envelope.signatures
        if (signatures.size != ArchiveAnchorSpec.SUPPORTED_ALGORITHMS.size) {
            WizardLogger.w(TAG, "归档锚点必须恰好包含三种算法签名")
            return null
        }
        val message = ArchiveAnchorSpec.canonicalMessage(actualSha)

        val ed = signatures[ArchiveAnchorSpec.ALG_ED25519]
        if (ed == null) {
            WizardLogger.w(TAG, "归档锚点缺少 Ed25519 签名")
            return null
        }
        val edStart = System.nanoTime()
        val edOk = ManifestVerifier.verifyEd25519Envelope(ed.keyId, message, ed.bytes)
        val edMs = (System.nanoTime() - edStart) / 1_000_000.0
        if (!edOk) {
            WizardLogger.w(TAG, "归档锚点 Ed25519 验签失败（keyId=${ed.keyId}）")
            return null
        }

        val ml = signatures[ArchiveAnchorSpec.ALG_ML_DSA_44]
        if (ml == null) {
            WizardLogger.w(TAG, "归档锚点缺少 ML-DSA-44 签名")
            return null
        }
        val mlStart = System.nanoTime()
        val mlOk = ManifestVerifier.verifyMlDsa44Envelope(ml.keyId, message, ml.bytes)
        val mlMs = (System.nanoTime() - mlStart) / 1_000_000.0
        if (!mlOk) {
            WizardLogger.w(TAG, "归档锚点 ML-DSA-44 验签失败（keyId=${ml.keyId}）")
            return null
        }

        val slh = signatures[ArchiveAnchorSpec.ALG_SLH_DSA_SHA2_192S]
        if (slh == null) {
            WizardLogger.w(TAG, "归档锚点缺少 SLH-DSA-SHA2-192s 签名")
            return null
        }
        val slhStart = System.nanoTime()
        val slhOk = slh.keyId == ArchiveAnchorSpec.SLH_KEY_ID &&
            verifySlhDsa192sRaw(
                Base64.getDecoder().decode(ArchiveAnchorSpec.SLH_PUBLIC_KEY_BASE64),
                message,
                slh.bytes,
            )
        val slhMs = (System.nanoTime() - slhStart) / 1_000_000.0
        if (!slhOk) {
            WizardLogger.w(TAG, "归档锚点 SLH-DSA-SHA2-192s 验签失败（keyId=${slh.keyId}）")
            return null
        }

        val anchor = parseAnchor(originalBytes)
        if (anchor == null) {
            WizardLogger.w(TAG, "归档锚点正文校验失败，拒绝使用")
            return null
        }
        WizardLogger.i(
            TAG,
            String.format(
                Locale.US,
                "归档锚点三签验证通过：epoch=%d，Ed25519 %.1f ms，ML-DSA-44 %.1f ms，SLH-DSA-192s %.1f ms，合计 %.1f ms",
                anchor.epoch,
                edMs,
                mlMs,
                slhMs,
                edMs + mlMs + slhMs,
            ),
        )
        return anchor
    }

    /** 解析并校验锚点正文；只能在校验签名后调用。 */
    internal fun parseAnchor(raw: ByteArray): ArchiveAnchor? = runCatching {
        val root = JSONObject(String(raw, Charsets.UTF_8))
        require(root.optString("format") == ArchiveAnchorSpec.FORMAT) { "锚点格式不受支持" }
        val epoch = root.optInt("epoch", 0)
        require(epoch > 0) { "锚点 epoch 非法" }
        val issuedAt = root.optString("issuedAt").trim()
        require(issuedAt.isNotEmpty()) { "锚点签发时间为空" }
        val keysJson = root.getJSONArray("keys")
        require(keysJson.length() > 0) { "锚点没有声明任何密钥" }
        val keys = (0 until keysJson.length()).map { index ->
            val item = keysJson.getJSONObject(index)
            val alg = item.getString("alg")
            require(alg in ArchiveAnchorSpec.SUPPORTED_ALGORITHMS) { "锚点包含不支持的算法：$alg" }
            val keyId = item.getString("keyId").trim()
            require(keyId.isNotEmpty()) { "锚点 keyId 为空" }
            val publicKey = item.getString("publicKey").trim()
            val publicBytes = Base64.getDecoder().decode(publicKey)
            require(publicBytes.size == ArchiveAnchorSpec.expectedPublicKeyBytes(alg)) { "锚点公钥长度非法：$alg" }
            require(Base64.getEncoder().encodeToString(publicBytes) == publicKey) { "锚点公钥不是规范 base64" }
            ArchiveAnchorKey(alg, keyId, publicKey)
        }
        require(keys.map { it.keyId }.toSet().size == keys.size) { "锚点 keyId 重复" }
        require(keys.map { it.alg }.toSet() == ArchiveAnchorSpec.SUPPORTED_ALGORITHMS) {
            "锚点必须覆盖 Ed25519、ML-DSA-44 与 SLH-DSA-SHA2-192s"
        }
        val revokedJson = root.optJSONArray("revokedKeyIds") ?: JSONArray()
        val revoked = (0 until revokedJson.length()).map { revokedJson.getString(it).trim() }
        require(revoked.all { it.isNotEmpty() }) { "锚点撤销列表包含空 keyId" }
        require(revoked.toSet().size == revoked.size) { "锚点撤销列表 keyId 重复" }
        require(revoked.none { id -> keys.any { it.keyId == id } }) { "锚点同时声明信任并撤销同一 keyId" }
        ArchiveAnchor(
            format = ArchiveAnchorSpec.FORMAT,
            epoch = epoch,
            issuedAt = issuedAt,
            keys = keys,
            revokedKeyIds = revoked,
        )
    }.onFailure { WizardLogger.w(TAG, "归档锚点解析失败：${it.message}") }.getOrNull()

    internal fun verifySlhDsa192sRaw(publicRaw: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicRaw.size != ArchiveAnchorSpec.SLH_PUBLIC_KEY_BYTES ||
            signature.size != ArchiveAnchorSpec.SLH_SIGNATURE_BYTES
        ) {
            return false
        }
        return runCatching {
            val signer = SLHDSASigner()
            signer.init(false, SLHDSAPublicKeyParameters(SLHDSAParameters.sha2_192s, publicRaw))
            signer.verifySignature(message, signature)
        }.getOrDefault(false)
    }

    private fun parseEnvelope(text: String): AnchorEnvelope? = runCatching {
        val root = JSONObject(text)
        require(root.optString("format") == ArchiveAnchorSpec.ENVELOPE_FORMAT) { "锚点信封格式不受支持" }
        val payload = root.getJSONObject("payload")
        val domain = payload.getString("domain")
        val file = payload.getString("file")
        val sha = payload.getString("sha256")
        require(Regex("^[0-9a-f]{64}$").matches(sha)) { "锚点摘要格式非法" }
        val array = root.getJSONArray("signatures")
        val signatures = LinkedHashMap<String, AnchorSignature>()
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val alg = item.getString("alg")
            require(alg in ArchiveAnchorSpec.SUPPORTED_ALGORITHMS) { "锚点信封包含不支持的算法：$alg" }
            val keyId = item.getString("keyId").trim()
            require(keyId.isNotEmpty()) { "锚点签名 keyId 为空" }
            val sigText = item.getString("sig").trim()
            require(sigText.isNotEmpty()) { "锚点签名为空" }
            val bytes = Base64.getDecoder().decode(sigText)
            require(signatures.put(alg, AnchorSignature(alg, keyId, bytes)) == null) {
                "锚点信封重复声明算法：$alg"
            }
        }
        AnchorEnvelope(domain, file, sha, signatures)
    }.onFailure { WizardLogger.w(TAG, "归档锚点信封解析失败：${it.message}") }.getOrNull()
}

/** 本地保存的一份已三签校验的归档锚点。 */
data class VerifiedArchiveAnchor(
    val anchor: ArchiveAnchor,
    val anchorSha256: String,
    val verifiedAt: Long,
)

/**
 * 归档锚点本地缓存。
 *
 * 只在磁盘保存原始锚点、三签信封与校验元数据；读取时重新验签，任何缓存文件被篡改都会返回 null。
 * 同一 epoch 不允许替换正文，新锚点必须提升 epoch，防止镜像回滚或同纪元替换。
 */
class ArchiveAnchorCache(private val dir: File) {

    private val rawFile: File get() = File(dir, "anchor.json")
    private val envelopeFile: File get() = File(dir, "anchor.envelope.json")
    private val metaFile: File get() = File(dir, "meta.json")

    fun load(): VerifiedArchiveAnchor? {
        if (!rawFile.isFile || !envelopeFile.isFile || !metaFile.isFile) return null
        val raw = runCatching { rawFile.readBytes() }.getOrNull() ?: return null
        val envelope = runCatching { envelopeFile.readText() }.getOrNull() ?: return null
        val meta = runCatching { JSONObject(metaFile.readText()) }.getOrNull() ?: return null
        val actualSha = ArchiveAnchorSpec.sha256Hex(raw)
        if (meta.optString("anchorSha256") != actualSha) {
            WizardLogger.w(TAG, "归档锚点缓存摘要不匹配，已忽略")
            return null
        }
        val verifiedAt = meta.optLong("verifiedAt", 0L)
        if (verifiedAt <= 0L) {
            WizardLogger.w(TAG, "归档锚点缓存缺少验签时间，已忽略")
            return null
        }
        val anchor = ArchiveAnchorVerifier.verifyAndParse(raw, envelope) ?: return null
        if (meta.optInt("epoch", -1) != anchor.epoch) {
            WizardLogger.w(TAG, "归档锚点缓存 epoch 不一致，已忽略")
            return null
        }
        return VerifiedArchiveAnchor(anchor, actualSha, verifiedAt)
    }

    /** 先三签验签与纪元检查，通过后才落盘；锁定期间失败不写缓存。 */
    fun saveVerified(raw: ByteArray, envelopeText: String): VerifiedArchiveAnchor? {
        val anchor = ArchiveAnchorVerifier.verifyAndParse(raw, envelopeText) ?: return null
        val sha = ArchiveAnchorSpec.sha256Hex(raw)
        val existing = load()
        if (existing != null) {
            if (anchor.epoch < existing.anchor.epoch) {
                WizardLogger.w(
                    TAG,
                    "拒绝回滚归档锚点：缓存 epoch=${existing.anchor.epoch}，新锚点 epoch=${anchor.epoch}",
                )
                return null
            }
            if (anchor.epoch == existing.anchor.epoch && existing.anchorSha256 != sha) {
                WizardLogger.w(TAG, "同一 epoch 不允许替换归档锚点正文，请提升 epoch")
                return null
            }
        }
        val saved = runCatching {
            dir.mkdirs()
            rawFile.writeBytes(raw)
            envelopeFile.writeText(envelopeText)
            val now = System.currentTimeMillis()
            metaFile.writeText(
                JSONObject()
                    .put("anchorSha256", sha)
                    .put("epoch", anchor.epoch)
                    .put("verifiedAt", now)
                    .toString(),
            )
            VerifiedArchiveAnchor(anchor, sha, now)
        }.onFailure { WizardLogger.w(TAG, "写入归档锚点缓存失败：${it.message}") }.getOrNull()
        return saved
    }

    fun clear() {
        runCatching { dir.deleteRecursively() }
    }

    private companion object {
        const val TAG = "ArchiveAnchorCache"
    }
}

/**
 * 归档锚点下载与缓存策略。
 *
 * - 网络失败：允许回退到上一次已验签的缓存；
 * - 下载到锚点但三签/正文/纪元校验失败：直接失败，不回退到旧锚点；
 * - 缓存超过 24 小时才尝试刷新，避免每次启动都打公网。
 */
object ArchiveAnchorRepository {

    private const val TAG = "ArchiveAnchor"
    private const val MAX_CACHE_AGE_MS = 24 * 60 * 60 * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    val urls: List<String> = listOf(
        "https://raw.githubusercontent.com/Lisir2002/Wizard-box/main/archive-anchor.json",
        "https://github.com/Lisir2002/Wizard-box/raw/main/archive-anchor.json",
    )

    private fun cache(context: android.content.Context): ArchiveAnchorCache =
        ArchiveAnchorCache(File(context.filesDir, "archive"))

    fun loadCache(context: android.content.Context): VerifiedArchiveAnchor? = cache(context).load()

    /** 缓存未过期直接使用；过期则联网刷新，网络失败才回退旧缓存。 */
    suspend fun refreshIfStale(
        context: android.content.Context,
        maxAgeMs: Long = MAX_CACHE_AGE_MS,
        now: Long = System.currentTimeMillis(),
    ): Result<VerifiedArchiveAnchor> = withContext(Dispatchers.IO) {
        val cached = cache(context).load()
        if (cached != null && now - cached.verifiedAt in 0 until maxAgeMs) {
            return@withContext Result.success(cached)
        }
        try {
            val fresh = fetchAndSave(context)
            Result.success(fresh)
        } catch (error: ArchiveAnchorNetworkException) {
            if (cached != null) {
                WizardLogger.w(TAG, "刷新归档锚点网络失败，使用已验签缓存：${error.message}")
                Result.success(cached)
            } else {
                Result.failure(IOException(error.message ?: "拉取归档锚点失败"))
            }
        } catch (error: ArchiveAnchorSecurityException) {
            WizardLogger.w(TAG, "归档锚点安全校验失败，拒绝使用：${error.message}")
            Result.failure(IOException(error.message ?: "归档锚点校验失败"))
        } catch (error: Exception) {
            WizardLogger.w(TAG, "归档锚点刷新失败：${error.message}")
            Result.failure(error)
        }
    }

    /** 强制联网刷新；网络失败时回退到上一次已验签缓存，安全校验失败绝不回退。 */
    suspend fun refresh(context: android.content.Context): Result<VerifiedArchiveAnchor> =
        withContext(Dispatchers.IO) {
            val cached = cache(context).load()
            try {
                Result.success(fetchAndSave(context))
            } catch (error: ArchiveAnchorNetworkException) {
                if (cached != null) {
                    WizardLogger.w(TAG, "强制刷新归档锚点网络失败，使用已验签缓存：${error.message}")
                    Result.success(cached)
                } else {
                    WizardLogger.w(TAG, "归档锚点刷新失败：${error.message}")
                    Result.failure(IOException(error.message ?: "拉取归档锚点失败"))
                }
            } catch (error: ArchiveAnchorSecurityException) {
                WizardLogger.w(TAG, "归档锚点安全校验失败，拒绝使用：${error.message}")
                Result.failure(IOException(error.message ?: "归档锚点校验失败"))
            } catch (error: Exception) {
                WizardLogger.w(TAG, "归档锚点刷新失败：${error.message}")
                Result.failure(error)
            }
        }

    private suspend fun fetchAndSave(context: android.content.Context): VerifiedArchiveAnchor {
        var networkFailure: Throwable? = null
        for (source in GithubMirror.ordered(urls.flatMap { KernelManifest.candidates(it) })) {
            val stamp = System.currentTimeMillis()
            val raw: ByteArray
            val envelopeText: String
            try {
                raw = download("$source?t=$stamp", "归档锚点")
                envelopeText = download("$source.envelope.json?t=$stamp", "归档锚点三签信封")
                    .toString(Charsets.UTF_8)
            } catch (error: IOException) {
                networkFailure = error
                WizardLogger.w(TAG, "归档锚点线路失败：${GithubMirror.label(source)}，${error.message}")
                continue
            }
            val saved = cache(context).saveVerified(raw, envelopeText)
            if (saved == null) {
                throw ArchiveAnchorSecurityException("归档锚点三签验签或纪元校验失败：${GithubMirror.label(source)}")
            }
            WizardLogger.i(TAG, "归档锚点已更新：epoch=${saved.anchor.epoch}（${GithubMirror.label(source)}）")
            return saved
        }
        throw ArchiveAnchorNetworkException(networkFailure?.message ?: "连不上归档锚点仓库")
    }

    private fun download(url: String, label: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Wizard MagicBox-Anchor")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("${label}返回 HTTP ${response.code}")
            return response.body?.bytes() ?: throw IOException("${label}为空")
        }
    }

    private class ArchiveAnchorNetworkException(message: String) : IOException(message)
    private class ArchiveAnchorSecurityException(message: String) : IOException(message)
}