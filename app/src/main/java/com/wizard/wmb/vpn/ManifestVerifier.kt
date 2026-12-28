package com.wizard.wmb.vpn

import com.wizard.wmb.log.WizardLogger
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.signers.MLDSASigner
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** 清单类型：域标识、文件名与签名语义绑定，防止把一类清单的签名挪用到另一类清单。 */
enum class ManifestDomain(val id: String, val fileName: String) {
    KERNEL("kernel", "kernel.json"),
    VERSION("version", "version.json"),
    FONTS("fonts", "fonts.json"),
    ROOTFS("rootfs", "rootfs.json"),
}

/**
 * 双签名信封的解析与规范化编码。
 *
 * 信封格式 `wmb-signature-v2` 放在旧 `.sig` 旁路签名之外，旧客户端继续读 `.sig`，
 * 新客户端优先验证信封；信封存在但无效时立即失败，不回退旧签名。
 *
 * 被签名字节固定为四行 ASCII/UTF-8 文本，避免 JSON 序列化顺序差异：
 *
 *     WMB-MANIFEST-V2
 *     <domain>
 *     <manifest fileName>
 *     <payload sha256 lowercase hex>
 *
 * 末尾带换行。Ed25519 与 ML-DSA-44 都对同一份字节签名。
 */
internal object ManifestEnvelope {

    const val FORMAT = "wmb-signature-v2"
    const val MESSAGE_PREFIX = "WMB-MANIFEST-V2"
    const val ALG_ED25519 = "ed25519"
    const val ALG_ML_DSA_44 = "ml-dsa-44"

    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    data class Payload(val domain: String, val file: String, val sha256: String)

    data class Signature(val alg: String, val keyId: String, val bytes: ByteArray)

    data class Parsed(val payload: Payload, val signatures: List<Signature>)

    fun canonicalMessage(payload: Payload): ByteArray =
        "$MESSAGE_PREFIX\n${payload.domain}\n${payload.file}\n${payload.sha256}\n"
            .toByteArray(Charsets.UTF_8)

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xff
            out[i * 2] = digits[value ushr 4]
            out[i * 2 + 1] = digits[value and 0x0f]
        }
        return String(out)
    }

    fun parse(text: String): Parsed? = runCatching { parseOrThrow(text) }.getOrNull()

    private fun parseOrThrow(text: String): Parsed {
        val root = JSONObject(text)
        require(root.optString("format") == FORMAT) { "信封格式不受支持" }
        val payloadJson = root.getJSONObject("payload")
        val payload = Payload(
            domain = payloadJson.getString("domain"),
            file = payloadJson.getString("file"),
            sha256 = payloadJson.getString("sha256"),
        )
        require(payload.domain.isNotBlank() && payload.file.isNotBlank()) { "签名域为空" }
        require(SHA256_HEX.matches(payload.sha256)) { "摘要格式非法" }
        val array = root.getJSONArray("signatures")
        require(array.length() > 0) { "信封没有签名" }
        val signatures = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val sigText = item.getString("sig").trim()
            require(sigText.isNotEmpty()) { "签名为空" }
            Signature(
                alg = item.getString("alg"),
                keyId = item.getString("keyId"),
                bytes = Base64.getDecoder().decode(sigText),
            )
        }
        return Parsed(payload, signatures)
    }
}

/**
 * 发布清单数字签名验签。
 *
 * 兼容两代格式：
 * - 旧版旁路 `<清单>.sig`：Ed25519 单签，直接签清单原始字节，供旧客户端与未发布信封的清单使用；
 * - 新版旁路 `<清单>.envelope.json`：域分离双签信封，要求 Ed25519 与 ML-DSA-44 同时通过；
 *   信封存在时绝不回退旧签名，避免解析到坏信封后静默降级。
 *
 * Ed25519 由 BouncyCastle 提供（minSdk 26 没有系统原生 Ed25519）；
 * 后量子签名使用 NIST FIPS 204 的 ML-DSA-44（BouncyCastle 1.86）。
 * 发布私钥只保存在发布机 `keys/`（不入库、不上云）；公钥内置在应用中作为信任根。
 *
 * 信任窗口由 app 版本与密钥状态驱动，不依赖设备本地时钟（本地时间可被用户修改或漂移）：
 * 从 `DUAL_SIGN_REQUIRED_VERSION_CODE` 起，客户端不再接受仅旧版 `.sig` 的清单；
 * 旧 Ed25519 公钥仍用于验证历史 `.sig`，但不再被信任用于签发新的双签信封。
 */
object ManifestVerifier {

    private const val TAG = "ManifestVerifier"

    /**
     * 清单签名公钥：base64 单行裸公钥（32 字节）。
     *
     * 正式发布公钥 2026-12-15（scripts/sign-manifest.py generate-key 生成，
     * 私钥只留发布机，keys/ 不入库）。密钥轮换时才替换该常量：
     * 生成新密钥对 → 粘贴脚本打印的常量 → 用新私钥重签全部清单并随包上传 `.sig`。
     * 详见 scripts/README-signing.md。
     */
    const val MANIFEST_PUBLIC_KEY_BASE64: String = "gb1U2I4ZFqW5CAeHEofsbMrOi/0jo0xW/CCP+Vw2pYY="

    /**
     * 仓库迁移到 Wizard-box 后的新发布公钥（2026-12-25 生成，私钥只在发布机 keys/ 下）。
     * 旧公钥继续保留用于验证尚未重签的 fonts/fonts.json 等既有清单。
     */
    const val MANIFEST_PUBLIC_KEY_BASE64_2026_12_25: String = "DxaGt51oAwGeAPjOYFEbZRlnYE/U9exLLbi0jBowkvk="

    /** ML-DSA-44 发布公钥（1312 字节裸公钥的 base64，2026-12-25 生成，私钥只在发布机 keys/ 下）。 */
    const val MANIFEST_MLDSA44_PUBLIC_KEY_BASE64: String =
        "peDnbfK+CAiHyp0vEMMXbR6ypPiyiqtafevVv7N1mCYTgyMS0+vqStfXR6QgUUgVpjhwyBpCCArM4GL3kPmb3RG+9Ct8Vf9Ulriz" +
        "ZT96TkgD8CkGIsAl90kL9KJzVlaDltGDP67SI0ki+i1aoC1BGsyk6OSSIqTEtLP7slicmA/dQloM6oKenpdqcgC1qCFrSQg8bvJ9" +
        "mQe2sAq1r75aU+mPUjbLesonRUn7fEC9gnU9K+jJJvTqD7lRzh8slHYu9/ZjahT1kj92N5RdcXsdBck2Y8MUmGzudFzduznR6snt" +
        "X6ep5cV5vfIQSPqZIdu9V1yezTC4MBW+hzrxvblRtuzkT97S30e9+ILwmBxIovTOCu606Mp6FZ/U5xtZEfQBssOzm8ssbKIbp61D" +
        "1pfJS2ewRjEF3db5Io+0KYHKbTCX4PLFfco5HptmbE83DeqIJ1iappVgPYf6LxXVEMjG7Oi+8mquJHFm5xExO1RG7Z5KahzRlAJI" +
        "Cl0cSnzlUve0wJuJo35qeywQEYzaPb2LddlOMqZ730F8dZ7UX0nbDfYrYQG8Bycv2zZOn29AU+I8PT/u8LsvpyBDgx2PiGOOB7NQ" +
        "ogHKVjk6Saqsuo2ZAEoaHfY9cx+YlxNyBNFZoZ5Ej24zEMklrp8ECyk01vZnzvcMDxPyHvCvIjnOdOxjZOCr2mYaONUZiCgWJhbb" +
        "gw/SGpVkq5W2FltHPFIrf7L3gheYwwse4+PWC7kD6wUujgsAslfzE/sI9rnUTqpM0lOIbCfjpN9brEMsQMXy629D9AWASAwEaRza" +
        "vbszl3PvAwLWVTTa0HEknPH8rg88VJ75mL4H8JtDges3SRWPOcvE0vISWcMxP2PQ+hUVpynn+ytR17TZuiXwWm8PNK0p6rdjj247" +
        "XzJ6EJqvJ22XrJbBVvepOAKpa6Ope5ssgPDGwW596hXvcQPLzHCNKfIDHb+6CzfigF9xPEVgt6B57E0srIj4htBUQwSeI5C1aG86" +
        "AglLXcgfHGxaqJ4ohj4gLdTfiX/XqtOXS0G4HpviiajZVBGib8kJrbMO/ss2ONGDL9rffAdx2X1hm+4TBpBfD5x67z+5MDdoQd9B" +
        "mjG8jXrdMaUi32RCFLIc0CvInwetGY/zbWal8QpmfzjLCr6t/t5zKdgsP7mB/kqhn19T40EJDX9HYgHO+UDCrVo8bYyKq/6YQm2P" +
        "BXoH5yzUyyuRNRgSzwPjm1BAd4/N7zVntEUKxU6tsQBdlEkORUKtZ/QvbM/MYnMBCEsv/65MDIk6jJ2R/R74WDGPHZXdbyDZ3sFG" +
        "iEYtjDir3EsIuF/lCIcQvYdz7kRDCXb/BC4VggLR19P8Xl5MfPvijxlSTUxZX9Wq/hbtmEmBucICMHH6ZIrqWoQmVcHSY+oWoHw8" +
        "S7VTW8xU6PWFbbDSidu4JIB6d/Y1TSbOzqwrfuGSMnNXSr/e96fjPaYF/Sr+gWbJ/meezJvQtyiDEzZU2H2fJSizFDH9pujQIJQA" +
        "W1otadI4OG/85Z2ic+Yt/MgVJFkBWNvCzkd6P8Pcedk4nvknI0WZ26xO/eD4pHtUpTLEzAKhFFrDLJFw+vdRBUHv12ra1XmzdspY" +
        "hgVwV0REzaoIamSvmAGRk2KkwQTmKOSGBv7tztLbmo+DyKbCRnVCYLAEvDPWMZe1bpaBDKIXrp9VHVA7C4pX1nMkStBXgWdhsoC3" +
        "e8N27xDzekHbQ7jn/ySvp4Nse2e5CullRCXtBaivs8EPcxsQuw=="

    private const val ED25519_KEY_ID_2026_12_15 = "wmb-ed25519-2026-12-15"
    private const val ED25519_KEY_ID_2026_12_25 = "wmb-ed25519-2026-12-25"
    private const val MLDSA44_KEY_ID = "wmb-mldsa44-2026-12-25"

    /**
     * 强制双签的 app versionCode 阈值。
     *
     * versionCode 达到该值的客户端必须取得并验证 wmb-signature-v2 信封，
     * 缺失信封即失败；旧 `.sig` 只继续发布给旧客户端读取，不再作为新客户端的降级路径。
     */
    const val DUAL_SIGN_REQUIRED_VERSION_CODE = 1

    /** 旧版 `.sig` 兼容验签仍信任的 Ed25519 公钥（含已退出新信封签发的旧公钥） */
    private val LEGACY_ED25519_PUBLIC_KEYS: List<String> = listOf(
        MANIFEST_PUBLIC_KEY_BASE64_2026_12_25,
        MANIFEST_PUBLIC_KEY_BASE64,
    )

    /**
     * 双签信封 Ed25519 信任表：只列处于 ACTIVE 状态的密钥。
     * `2026-12-15` 旧公钥已退出新信封签发，仅保留在旧 `.sig` 兼容集合中。
     */
    private val ED25519_ENVELOPE_KEYS_BY_ID: Map<String, String> = mapOf(
        ED25519_KEY_ID_2026_12_25 to MANIFEST_PUBLIC_KEY_BASE64_2026_12_25,
    )

    /** 双签信封 ML-DSA-44 信任表：按 keyId 选钥，轮换时在此并存新旧公钥。 */
    private val MLDSA44_ENVELOPE_KEYS_BY_ID: Map<String, String> = mapOf(
        MLDSA44_KEY_ID to MANIFEST_MLDSA44_PUBLIC_KEY_BASE64,
    )

    private val SUPPORTED_ENVELOPE_ALGORITHMS = setOf(
        ManifestEnvelope.ALG_ED25519,
        ManifestEnvelope.ALG_ML_DSA_44,
    )

    /** Ed25519 裸公钥长度（字节） */
    private const val ED25519_PUBLIC_KEY_BYTES = 32

    /** Ed25519 签名长度（字节） */
    private const val ED25519_SIGNATURE_BYTES = 64

    /** ML-DSA-44 公钥与签名长度（字节，FIPS 204） */
    private const val MLDSA44_PUBLIC_KEY_BYTES = 1312
    private const val MLDSA44_SIGNATURE_BYTES = 2420

    /**
     * 旧版旁路签名验签：对清单原文直接做 Ed25519 验签。
     * 保留给尚未发布双签信封的清单与旧客户端兼容路径。
     */
    fun verify(originalBytes: ByteArray, sigText: String): Boolean {
        val signature = decodeBase64(sigText.trim())
        if (signature == null || signature.size != ED25519_SIGNATURE_BYTES) {
            WizardLogger.w(TAG, "签名缺失或格式不对，验签失败")
            return false
        }
        val ok = LEGACY_ED25519_PUBLIC_KEYS.any { key ->
            val publicRaw = decodeBase64(key) ?: return@any false
            verifyEd25519Raw(publicRaw, originalBytes, signature)
        }
        if (!ok) WizardLogger.w(TAG, "签名未通过，拒绝使用该清单")
        return ok
    }

    /**
     * 新版双签信封验签：摘要、域、文件名、Ed25519 与 ML-DSA-44 必须全部通过。
     * 任何缺失、未知算法、重复算法、错误 keyId 都直接失败。
     */
    fun verifyEnvelope(originalBytes: ByteArray, envelopeText: String, domain: ManifestDomain): Boolean {
        val parsed = ManifestEnvelope.parse(envelopeText)
        if (parsed == null) {
            WizardLogger.w(TAG, "双签信封格式非法，拒绝对清单的信任")
            return false
        }
        val payload = parsed.payload
        if (payload.domain != domain.id || payload.file != domain.fileName) {
            WizardLogger.w(
                TAG,
                "双签信封域不匹配：期望 ${domain.id}/${domain.fileName}，实际 ${payload.domain}/${payload.file}",
            )
            return false
        }
        val actualSha = ManifestEnvelope.sha256Hex(originalBytes)
        if (payload.sha256 != actualSha) {
            WizardLogger.w(TAG, "双签信封摘要与清单原文不匹配，拒绝使用")
            return false
        }
        val byAlg = LinkedHashMap<String, ManifestEnvelope.Signature>()
        for (signature in parsed.signatures) {
            if (signature.alg !in SUPPORTED_ENVELOPE_ALGORITHMS) {
                WizardLogger.w(TAG, "双签信封包含不受支持的算法：${signature.alg}")
                return false
            }
            if (byAlg.put(signature.alg, signature) != null) {
                WizardLogger.w(TAG, "双签信封重复声明算法：${signature.alg}")
                return false
            }
        }
        val message = ManifestEnvelope.canonicalMessage(payload)
        val totalStart = System.nanoTime()

        val ed = byAlg[ManifestEnvelope.ALG_ED25519]
        if (ed == null) {
            WizardLogger.w(TAG, "双签信封缺少 Ed25519 签名")
            return false
        }
        val edKey = ED25519_ENVELOPE_KEYS_BY_ID[ed.keyId]
        val edPublicRaw = edKey?.let { decodeBase64(it) }
        val edStart = System.nanoTime()
        val edOk = edPublicRaw != null && verifyEd25519Raw(edPublicRaw, message, ed.bytes)
        val edMs = (System.nanoTime() - edStart) / 1_000_000.0
        if (!edOk) {
            WizardLogger.w(TAG, "双签信封 Ed25519 验签失败（keyId=${ed.keyId}）")
            return false
        }

        val pq = byAlg[ManifestEnvelope.ALG_ML_DSA_44]
        if (pq == null) {
            WizardLogger.w(TAG, "双签信封缺少 ML-DSA-44 签名")
            return false
        }
        val pqKey = MLDSA44_ENVELOPE_KEYS_BY_ID[pq.keyId]
        val pqPublicRaw = pqKey?.let { decodeBase64(it) }
        val pqStart = System.nanoTime()
        val pqOk = pqPublicRaw != null && verifyMlDsa44Raw(pqPublicRaw, message, pq.bytes)
        val pqMs = (System.nanoTime() - pqStart) / 1_000_000.0
        if (!pqOk) {
            WizardLogger.w(TAG, "双签信封 ML-DSA-44 验签失败（keyId=${pq.keyId}）")
            return false
        }
        val totalMs = (System.nanoTime() - totalStart) / 1_000_000.0
        WizardLogger.i(
            TAG,
            String.format(
                Locale.US,
                "双签验签通过：%s/%s，Ed25519 %.1f ms，ML-DSA-44 %.1f ms，合计 %.1f ms",
                domain.id,
                domain.fileName,
                edMs,
                pqMs,
                totalMs,
            ),
        )
        return true
    }

    /** 当前 app 版本是否仍允许回退旧版 `.sig`；达到强制双签阈值后返回 false。 */
    fun legacyFallbackAllowed(versionCode: Int): Boolean =
        versionCode < DUAL_SIGN_REQUIRED_VERSION_CODE

    /**
     * 清单验签统一入口：
     * - 信封存在时只认双签信封，禁止回退旧 `.sig`；
     * - 信封未发布（由调用方传 null）时才兼容旧 Ed25519 旁路签名。
     */
    fun verifyManifest(
        originalBytes: ByteArray,
        envelopeText: String?,
        legacySigText: String?,
        domain: ManifestDomain,
        allowLegacyFallback: Boolean = true,
    ): Boolean = when {
        envelopeText != null -> verifyEnvelope(originalBytes, envelopeText, domain)
        !allowLegacyFallback -> {
            WizardLogger.w(TAG, "当前版本已强制双签，缺少签名信封，拒绝使用清单")
            false
        }
        legacySigText != null -> verify(originalBytes, legacySigText)
        else -> {
            WizardLogger.w(TAG, "清单没有可用的签名信封或旁路签名")
            false
        }
    }

    /** 使用指定 base64 裸公钥验签，供密钥轮换与单元测试使用 */
    internal fun verifyWithKey(
        originalBytes: ByteArray,
        sigText: String,
        publicKeyBase64: String,
    ): Boolean {
        val signature = decodeBase64(sigText.trim())
        if (signature == null || signature.size != ED25519_SIGNATURE_BYTES) {
            WizardLogger.w(TAG, "签名缺失或格式不对，验签失败")
            return false
        }
        val publicKey = decodeBase64(publicKeyBase64)
        if (publicKey == null || publicKey.size != ED25519_PUBLIC_KEY_BYTES) {
            WizardLogger.w(TAG, "内置公钥格式不对，验签失败")
            return false
        }
        return verifyEd25519Raw(publicKey, originalBytes, signature)
    }

    /** 供归档锚点等独立信封复用当前 ACTIVE 的 Ed25519 信任表 */
    internal fun verifyEd25519Envelope(keyId: String, message: ByteArray, signature: ByteArray): Boolean {
        val publicRaw = ED25519_ENVELOPE_KEYS_BY_ID[keyId]?.let { decodeBase64(it) } ?: return false
        return verifyEd25519Raw(publicRaw, message, signature)
    }

    /** 供归档锚点等独立信封复用当前 ACTIVE 的 ML-DSA-44 信任表 */
    internal fun verifyMlDsa44Envelope(keyId: String, message: ByteArray, signature: ByteArray): Boolean {
        val publicRaw = MLDSA44_ENVELOPE_KEYS_BY_ID[keyId]?.let { decodeBase64(it) } ?: return false
        return verifyMlDsa44Raw(publicRaw, message, signature)
    }

    internal fun verifyEd25519Raw(publicRaw: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicRaw.size != ED25519_PUBLIC_KEY_BYTES || signature.size != ED25519_SIGNATURE_BYTES) {
            return false
        }
        return runCatching {
            val params = Ed25519PublicKeyParameters(publicRaw, 0)
            val signer = Ed25519Signer()
            signer.init(false, params)
            signer.update(message, 0, message.size)
            signer.verifySignature(signature)
        }.getOrDefault(false)
    }

    internal fun verifyMlDsa44Raw(publicRaw: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicRaw.size != MLDSA44_PUBLIC_KEY_BYTES || signature.size != MLDSA44_SIGNATURE_BYTES) {
            return false
        }
        return runCatching {
            val signer = MLDSASigner()
            signer.init(false, MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_44, publicRaw))
            signer.update(message, 0, message.size)
            signer.verifySignature(signature)
        }.getOrDefault(false)
    }

    /** base64 解码；空串与非法字符都算失败 */
    private fun decodeBase64(text: String): ByteArray? {
        if (text.isEmpty()) return null
        return runCatching { Base64.getDecoder().decode(text) }.getOrNull()
    }
}
