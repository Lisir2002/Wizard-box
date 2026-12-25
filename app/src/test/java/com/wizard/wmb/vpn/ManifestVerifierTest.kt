package com.wizard.wmb.vpn

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.util.Base64

class ManifestVerifierTest {

    private fun privateKey(seed: Int): Ed25519PrivateKeyParameters =
        Ed25519PrivateKeyParameters(
            ByteArray(32) { index -> ((index * 7 + seed) and 0xff).toByte() },
            0,
        )

    private fun publicKeyBase64(key: Ed25519PrivateKeyParameters): String =
        Base64.getEncoder().encodeToString(key.generatePublicKey().encoded)

    private fun sign(key: Ed25519PrivateKeyParameters, message: ByteArray): String {
        val signer = Ed25519Signer()
        signer.init(true, key)
        signer.update(message, 0, message.size)
        return Base64.getEncoder().encodeToString(signer.generateSignature())
    }

    @Test
    fun 正确签名通过() {
        val key = privateKey(1)
        val message = "{\"tag\":\"v0.0.1-rc36\"}".toByteArray()
        assertTrue(ManifestVerifier.verifyWithKey(message, sign(key, message), publicKeyBase64(key)))
    }

    @Test
    fun 篡改原文后验签失败() {
        val key = privateKey(2)
        val message = "{\"tag\":\"v0.0.1-rc36\"}".toByteArray()
        val signature = sign(key, message)
        val tampered = "{\"tag\":\"v0.0.1-rc99\"}".toByteArray()
        assertFalse(ManifestVerifier.verifyWithKey(tampered, signature, publicKeyBase64(key)))
    }

    @Test
    fun 使用其它公钥时验签失败() {
        val signerKey = privateKey(3)
        val otherKey = privateKey(4)
        val message = "manifest".toByteArray()
        assertFalse(
            ManifestVerifier.verifyWithKey(
                message,
                sign(signerKey, message),
                publicKeyBase64(otherKey),
            ),
        )
    }

    @Test
    fun 签名长度不对或格式非法时失败() {
        val key = privateKey(5)
        val message = "manifest".toByteArray()
        val raw = Base64.getDecoder().decode(sign(key, message))
        assertEquals(64, raw.size)
        val shortSig = Base64.getEncoder().encodeToString(raw.copyOfRange(0, 63))
        assertFalse(ManifestVerifier.verifyWithKey(message, shortSig, publicKeyBase64(key)))
        assertFalse(ManifestVerifier.verifyWithKey(message, "not-base64!!", publicKeyBase64(key)))
        assertFalse(ManifestVerifier.verifyWithKey(message, "", publicKeyBase64(key)))
    }

    @Test
    fun 内置生产公钥长度为32字节() {
        assertEquals(32, Base64.getDecoder().decode(ManifestVerifier.MANIFEST_PUBLIC_KEY_BASE64).size)
        assertEquals(32, Base64.getDecoder().decode(ManifestVerifier.MANIFEST_PUBLIC_KEY_BASE64_2026_12_25).size)
    }

    private fun fixture(name: String): ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("manifest/$name")) {
            "缺少测试样本 manifest/$name"
        }.use { it.readBytes() }

    private fun fixtureText(name: String): String = String(fixture(name), Charsets.UTF_8)

    private fun envelopeWith(envelope: String, transform: (MutableList<JSONObject>) -> Unit): String {
        val root = JSONObject(envelope)
        val signatures = root.getJSONArray("signatures")
        val items: MutableList<JSONObject> = MutableList(signatures.length()) { index ->
            JSONObject(signatures.getJSONObject(index).toString())
        }
        transform(items)
        val rebuilt = org.json.JSONArray()
        items.forEach { rebuilt.put(it) }
        root.put("signatures", rebuilt)
        return root.toString()
    }

    @Test
    fun 真实双签信封样本验证通过() {
        val raw = fixture("kernel-fixture.json")
        val envelope = fixtureText("kernel-fixture.envelope.json")
        assertTrue(ManifestVerifier.verifyEnvelope(raw, envelope, ManifestDomain.KERNEL))
        // 旧版 Ed25519 签名仍可被旧入口读取
        assertTrue(ManifestVerifier.verify(raw, fixtureText("kernel-fixture.sig")))
    }

    @Test
    fun 双签信封篡改原文时失败() {
        val raw = fixture("kernel-fixture.json")
        val tampered = String(raw, Charsets.UTF_8).replace("wmb-envelope", "wmb-envelopE").toByteArray()
        assertFalse(
            ManifestVerifier.verifyEnvelope(
                tampered,
                fixtureText("kernel-fixture.envelope.json"),
                ManifestDomain.KERNEL,
            ),
        )
    }

    @Test
    fun 双签信封域不匹配时失败() {
        val raw = fixture("kernel-fixture.json")
        val envelope = fixtureText("kernel-fixture.envelope.json")
        assertFalse(ManifestVerifier.verifyEnvelope(raw, envelope, ManifestDomain.VERSION))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, envelope, ManifestDomain.FONTS))
    }

    @Test
    fun 双签信封缺少任一算法时失败() {
        val raw = fixture("kernel-fixture.json")
        val envelope = fixtureText("kernel-fixture.envelope.json")
        val onlyEd = envelopeWith(envelope) { items -> items.removeAll { it.getString("alg") == "ml-dsa-44" } }
        val onlyPq = envelopeWith(envelope) { items -> items.removeAll { it.getString("alg") == "ed25519" } }
        assertFalse(ManifestVerifier.verifyEnvelope(raw, onlyEd, ManifestDomain.KERNEL))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, onlyPq, ManifestDomain.KERNEL))
    }

    @Test
    fun 双签信封重复或未知算法时失败() {
        val raw = fixture("kernel-fixture.json")
        val envelope = fixtureText("kernel-fixture.envelope.json")
        val duplicate = envelopeWith(envelope) { items -> items.add(JSONObject(items.first().toString())) }
        val unknown = envelopeWith(envelope) { items ->
            items.first { it.getString("alg") == "ed25519" }.put("alg", "rsa-pkcs1")
        }
        assertFalse(ManifestVerifier.verifyEnvelope(raw, duplicate, ManifestDomain.KERNEL))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, unknown, ManifestDomain.KERNEL))
    }

    @Test
    fun 双签信封任一签名被篡改时失败() {
        val raw = fixture("kernel-fixture.json")
        val envelope = fixtureText("kernel-fixture.envelope.json")
        val badEd = envelopeWith(envelope) { items ->
            val sig = items.first { it.getString("alg") == "ed25519" }
            val bytes = Base64.getDecoder().decode(sig.getString("sig"))
            bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
            sig.put("sig", Base64.getEncoder().encodeToString(bytes))
        }
        val badPq = envelopeWith(envelope) { items ->
            val sig = items.first { it.getString("alg") == "ml-dsa-44" }
            val bytes = Base64.getDecoder().decode(sig.getString("sig"))
            bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
            sig.put("sig", Base64.getEncoder().encodeToString(bytes))
        }
        assertFalse(ManifestVerifier.verifyEnvelope(raw, badEd, ManifestDomain.KERNEL))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, badPq, ManifestDomain.KERNEL))
    }

    @Test
    fun 双签信封keyId错误或信封格式非法时失败() {
        val raw = fixture("kernel-fixture.json")
        val envelope = fixtureText("kernel-fixture.envelope.json")
        val wrongPqKeyId = envelopeWith(envelope) { items ->
            items.first { it.getString("alg") == "ml-dsa-44" }.put("keyId", "wmb-mldsa44-old")
        }
        val wrongEdKeyId = envelopeWith(envelope) { items ->
            items.first { it.getString("alg") == "ed25519" }.put("keyId", "wmb-ed25519-2026-12-15")
        }
        val wrongFormat = JSONObject(envelope).put("format", "wmb-signature-v1").toString()
        assertFalse(ManifestVerifier.verifyEnvelope(raw, wrongPqKeyId, ManifestDomain.KERNEL))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, wrongEdKeyId, ManifestDomain.KERNEL))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, wrongFormat, ManifestDomain.KERNEL))
        assertFalse(ManifestVerifier.verifyEnvelope(raw, "not-json", ManifestDomain.KERNEL))
    }

    @Test
    fun 信封存在但无效时禁止回退旧签名() {
        val raw = fixture("kernel-fixture.json")
        val legacySig = fixtureText("kernel-fixture.sig")
        assertTrue(ManifestVerifier.verifyManifest(raw, null, legacySig, ManifestDomain.KERNEL, true))
        assertFalse(ManifestVerifier.verifyManifest(raw, "{broken", legacySig, ManifestDomain.KERNEL, true))
    }

    @Test
    fun 达到强制双签阈值后拒绝旧版签名回退() {
        val raw = fixture("kernel-fixture.json")
        val legacySig = fixtureText("kernel-fixture.sig")
        val threshold = ManifestVerifier.DUAL_SIGN_REQUIRED_VERSION_CODE
        assertFalse(ManifestVerifier.legacyFallbackAllowed(threshold))
        assertFalse(ManifestVerifier.verifyManifest(raw, null, legacySig, ManifestDomain.KERNEL, false))
        if (threshold > 0) {
            assertTrue(ManifestVerifier.legacyFallbackAllowed(threshold - 1))
        }
        // 有合法信封时不受阈值影响
        assertTrue(
            ManifestVerifier.verifyManifest(
                raw,
                fixtureText("kernel-fixture.envelope.json"),
                null,
                ManifestDomain.KERNEL,
                false,
            ),
        )
    }

    @Test
    fun 没有信封与旧签名时失败() {
        val raw = fixture("kernel-fixture.json")
        assertFalse(ManifestVerifier.verifyManifest(raw, null, null, ManifestDomain.KERNEL))
    }

    @Test
    fun LowMC保留资源仍随包携带() {
        val expectedSizes = mapOf("lowmcL1" to 118306, "lowmcL3" to 350101, "lowmcL5" to 752652)
        for ((name, size) in expectedSizes) {
            val bytes = requireNotNull(
                javaClass.classLoader?.getResourceAsStream(
                    "org/bouncycastle/pqc/crypto/picnic/$name.bin.properties",
                ),
            ) { "缺少保留资源 $name.bin.properties" }.use { it.readBytes() }
            assertEquals("$name 资源大小变化", size, bytes.size)
        }
    }

    @Test
    fun 内置MLDSA44公钥长度为1312字节() {
        assertEquals(
            1312,
            Base64.getDecoder().decode(ManifestVerifier.MANIFEST_MLDSA44_PUBLIC_KEY_BASE64).size,
        )
    }

}
