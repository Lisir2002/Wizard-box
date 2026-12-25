package com.wizard.wmb.vpn

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class ArchiveAnchorTest {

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
        val rebuilt = JSONArray()
        items.forEach { rebuilt.put(it) }
        root.put("signatures", rebuilt)
        return root.toString()
    }

    private fun flipSig(envelope: String, alg: String): String = envelopeWith(envelope) { items ->
        val item = items.first { it.getString("alg") == alg }
        val bytes = Base64.getDecoder().decode(item.getString("sig"))
        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
        item.put("sig", Base64.getEncoder().encodeToString(bytes))
    }

    @Test
    fun 生产归档锚点三签验证通过() {
        val raw = fixture("archive-anchor-fixture.json")
        val anchor = ArchiveAnchorVerifier.verifyAndParse(
            raw,
            fixtureText("archive-anchor-fixture.envelope.json"),
        )
        assertNotNull(anchor)
        assertEquals(ArchiveAnchorSpec.FORMAT, anchor!!.format)
        assertEquals(1, anchor.epoch)
        assertEquals(
            setOf(
                ArchiveAnchorSpec.ALG_ED25519,
                ArchiveAnchorSpec.ALG_ML_DSA_44,
                ArchiveAnchorSpec.ALG_SLH_DSA_SHA2_192S,
            ),
            anchor.keys.map { it.alg }.toSet(),
        )
        assertEquals(listOf("wmb-ed25519-2026-12-15"), anchor.revokedKeyIds)
        assertEquals(48, Base64.getDecoder().decode(ArchiveAnchorSpec.SLH_PUBLIC_KEY_BASE64).size)
    }

    @Test
    fun 篡改锚点原文或任一签名时失败() {
        val raw = fixture("archive-anchor-fixture.json")
        val envelope = fixtureText("archive-anchor-fixture.envelope.json")
        val tampered = String(raw, Charsets.UTF_8).replace("\"epoch\": 1", "\"epoch\": 9").toByteArray()
        assertNull(ArchiveAnchorVerifier.verifyAndParse(tampered, envelope))
        for (alg in ArchiveAnchorSpec.SUPPORTED_ALGORITHMS) {
            assertNull("篡改 $alg 签名必须失败", ArchiveAnchorVerifier.verifyAndParse(raw, flipSig(envelope, alg)))
        }
    }

    @Test
    fun 缺少任一算法签名或重复未知算法时失败() {
        val raw = fixture("archive-anchor-fixture.json")
        val envelope = fixtureText("archive-anchor-fixture.envelope.json")
        for (alg in ArchiveAnchorSpec.SUPPORTED_ALGORITHMS) {
            val missing = envelopeWith(envelope) { items -> items.removeAll { it.getString("alg") == alg } }
            assertNull("缺少 $alg 必须失败", ArchiveAnchorVerifier.verifyAndParse(raw, missing))
        }
        val duplicate = envelopeWith(envelope) { items -> items.add(JSONObject(items.first().toString())) }
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, duplicate))
        val unknown = envelopeWith(envelope) { items ->
            items.first().put("alg", "rsa-pkcs1")
        }
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, unknown))
    }

    @Test
    fun 错误keyId或签名域时失败() {
        val raw = fixture("archive-anchor-fixture.json")
        val envelope = fixtureText("archive-anchor-fixture.envelope.json")
        val oldEd = envelopeWith(envelope) { items ->
            items.first { it.getString("alg") == "ed25519" }.put("keyId", "wmb-ed25519-2026-12-15")
        }
        val wrongMl = envelopeWith(envelope) { items ->
            items.first { it.getString("alg") == "ml-dsa-44" }.put("keyId", "wmb-mldsa44-old")
        }
        val wrongSlh = envelopeWith(envelope) { items ->
            items.first { it.getString("alg") == "slh-dsa-sha2-192s" }.put("keyId", "wmb-slhdsa192s-old")
        }
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, oldEd))
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, wrongMl))
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, wrongSlh))

        val wrongDomain = JSONObject(envelope).also {
            it.getJSONObject("payload").put("domain", "kernel")
        }.toString()
        val wrongFile = JSONObject(envelope).also {
            it.getJSONObject("payload").put("file", "kernel.json")
        }.toString()
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, wrongDomain))
        assertNull(ArchiveAnchorVerifier.verifyAndParse(raw, wrongFile))
    }

    @Test
    fun 锚点正文非法时拒绝解析() {
        val base = JSONObject(fixtureText("archive-anchor-fixture.json"))
        assertNull(ArchiveAnchorVerifier.parseAnchor(JSONObject(base.toString()).put("format", "bad").toString().toByteArray()))
        assertNull(ArchiveAnchorVerifier.parseAnchor(JSONObject(base.toString()).put("epoch", 0).toString().toByteArray()))
        assertNull(
            ArchiveAnchorVerifier.parseAnchor(
                JSONObject(base.toString())
                    .put("revokedKeyIds", JSONArray().put("wmb-ed25519-2026-12-25"))
                    .toString()
                    .toByteArray(),
            ),
        )
        val missingAlg = JSONObject(base.toString())
        val keys = missingAlg.getJSONArray("keys")
        val filtered = JSONArray()
        for (i in 0 until keys.length()) {
            if (keys.getJSONObject(i).getString("alg") != "slh-dsa-sha2-192s") filtered.put(keys.getJSONObject(i))
        }
        missingAlg.put("keys", filtered)
        assertNull(ArchiveAnchorVerifier.parseAnchor(missingAlg.toString().toByteArray()))
    }

    @Test
    fun SLH_DSA裸验签拒绝错误长度与篡改签名() {
        val raw = fixture("archive-anchor-fixture.json")
        val envelope = JSONObject(fixtureText("archive-anchor-fixture.envelope.json"))
        val signatures = envelope.getJSONArray("signatures")
        var slhSig: ByteArray? = null
        for (i in 0 until signatures.length()) {
            val item = signatures.getJSONObject(i)
            if (item.getString("alg") == "slh-dsa-sha2-192s") {
                slhSig = Base64.getDecoder().decode(item.getString("sig"))
            }
        }
        val pub = Base64.getDecoder().decode(ArchiveAnchorSpec.SLH_PUBLIC_KEY_BASE64)
        val message = ArchiveAnchorSpec.canonicalMessage(ArchiveAnchorSpec.sha256Hex(raw))
        assertTrue(ArchiveAnchorVerifier.verifySlhDsa192sRaw(pub, message, slhSig!!))
        assertEquals(ArchiveAnchorSpec.SLH_SIGNATURE_BYTES, slhSig.size)
        assertFalse(ArchiveAnchorVerifier.verifySlhDsa192sRaw(pub.copyOf(47), message, slhSig))
        assertFalse(ArchiveAnchorVerifier.verifySlhDsa192sRaw(pub, message, slhSig.copyOf(100)))
        assertFalse(
            ArchiveAnchorVerifier.verifySlhDsa192sRaw(
                pub,
                message,
                slhSig.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() },
            ),
        )
    }

    @Test
    fun 缓存重新验签并阻止篡改回滚与同纪元替换() {
        val raw = fixture("archive-anchor-fixture.json")
        val envelope = fixtureText("archive-anchor-fixture.envelope.json")
        val epoch2Raw = fixture("archive-anchor-epoch2.json")
        val epoch2Envelope = fixtureText("archive-anchor-epoch2.envelope.json")
        val altRaw = fixture("archive-anchor-same-epoch-alt.json")
        val altEnvelope = fixtureText("archive-anchor-same-epoch-alt.envelope.json")
        val dir = Files.createTempDirectory("wmb-anchor-cache").toFile()
        try {
            val cache = ArchiveAnchorCache(dir)
            assertNull(cache.load())

            val saved = cache.saveVerified(raw, envelope)
            assertNotNull(saved)
            assertEquals(1, saved!!.anchor.epoch)
            val loaded = cache.load()
            assertNotNull(loaded)
            assertEquals(saved.anchorSha256, loaded!!.anchorSha256)
            assertTrue(loaded.verifiedAt > 0L)

            // 同一 epoch 不允许替换正文
            assertNull(cache.saveVerified(altRaw, altEnvelope))
            assertEquals(saved.anchorSha256, cache.load()!!.anchorSha256)

            // 更高 epoch 可以更新
            val saved2 = cache.saveVerified(epoch2Raw, epoch2Envelope)
            assertNotNull(saved2)
            assertEquals(2, saved2!!.anchor.epoch)

            // 旧 epoch 不能回滚
            assertNull(cache.saveVerified(raw, envelope))
            assertEquals(2, cache.load()!!.anchor.epoch)

            // 缓存原文或信封被篡改，读取必须失败
            File(dir, "anchor.json").appendText(" ")
            assertNull(cache.load())
            cache.saveVerified(epoch2Raw, epoch2Envelope)
            File(dir, "anchor.envelope.json").writeText("{broken")
            assertNull(cache.load())

            // 缺少 meta 元数据也必须重验失败
            cache.clear()
            cache.saveVerified(raw, envelope)
            File(dir, "meta.json").delete()
            assertNull(cache.load())

            cache.clear()
            assertFalse(dir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
    @Test
    fun 仓库根目录生产锚点与测试样本保持一致() {
        val root = listOf(File("../archive-anchor.json"), File("archive-anchor.json"))
            .firstOrNull { it.isFile }
            ?: error("找不到仓库根目录的 archive-anchor.json")
        val rootRaw = root.readBytes()
        val rootEnvelope = File(root.parentFile, "archive-anchor.json.envelope.json").readText()
        assertEquals(
            "生产锚点正文已变更，请同步测试样本",
            ArchiveAnchorSpec.sha256Hex(rootRaw),
            ArchiveAnchorSpec.sha256Hex(fixture("archive-anchor-fixture.json")),
        )
        assertEquals(
            "生产锚点信封已变更，请同步测试样本",
            rootEnvelope.trim(),
            fixtureText("archive-anchor-fixture.envelope.json").trim(),
        )
    }

}
