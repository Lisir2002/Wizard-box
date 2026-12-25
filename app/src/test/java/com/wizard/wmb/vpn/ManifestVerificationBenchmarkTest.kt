package com.wizard.wmb.vpn

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Locale

/**
 * JVM 上的验签耗时基线。
 *
 * 这里不是 Android 真机数据，而是 CI/开发机可复现的回归护栏：
 * 真机耗时通过发布日志里的「双签验签通过：... Ed25519 x ms，ML-DSA-44 y ms」采集。
 */
class ManifestVerificationBenchmarkTest {

    private fun fixture(name: String): ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("manifest/$name")) {
            "缺少测试样本 manifest/$name"
        }.use { it.readBytes() }

    private inline fun timedNanos(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return System.nanoTime() - start
    }

    @Test
    fun 双签验签耗时基线() {
        val raw = fixture("kernel-fixture.json")
        val envelope = String(fixture("kernel-fixture.envelope.json"), Charsets.UTF_8)
        val parsed = requireNotNull(ManifestEnvelope.parse(envelope))
        val message = ManifestEnvelope.canonicalMessage(parsed.payload)
        val edSig = parsed.signatures.first { it.alg == ManifestEnvelope.ALG_ED25519 }.bytes
        val pqSig = parsed.signatures.first { it.alg == ManifestEnvelope.ALG_ML_DSA_44 }.bytes
        val edPub = Base64.getDecoder().decode(ManifestVerifier.MANIFEST_PUBLIC_KEY_BASE64_2026_12_25)
        val pqPub = Base64.getDecoder().decode(ManifestVerifier.MANIFEST_MLDSA44_PUBLIC_KEY_BASE64)

        // 预热 JIT 与 BouncyCastle 静态初始化
        repeat(8) {
            assertTrue(ManifestVerifier.verifyEd25519Raw(edPub, message, edSig))
            assertTrue(ManifestVerifier.verifyMlDsa44Raw(pqPub, message, pqSig))
        }

        val pqRuns = 20
        val pqTimes = List(pqRuns) {
            assertTrue(ManifestVerifier.verifyMlDsa44Raw(pqPub, message, pqSig))
            timedNanos { assertTrue(ManifestVerifier.verifyMlDsa44Raw(pqPub, message, pqSig)) }
        }.sorted()

        val edRuns = 50
        val edTimes = List(edRuns) {
            timedNanos { assertTrue(ManifestVerifier.verifyEd25519Raw(edPub, message, edSig)) }
        }.sorted()

        val pqMedian = pqTimes[pqTimes.size / 2] / 1_000_000.0
        val pqP95 = pqTimes[(pqTimes.size * 95 / 100).coerceAtMost(pqTimes.lastIndex)] / 1_000_000.0
        val pqMin = pqTimes.first() / 1_000_000.0
        val pqMax = pqTimes.last() / 1_000_000.0
        val edMedian = edTimes[edTimes.size / 2] / 1_000_000.0
        println(
            String.format(
                Locale.US,
                "[benchmark] ML-DSA-44 verify on JVM: median=%.2f ms, p95=%.2f ms, min=%.2f ms, max=%.2f ms (n=%d)",
                pqMedian, pqP95, pqMin, pqMax, pqRuns,
            ),
        )
        println(
            String.format(
                Locale.US,
                "[benchmark] Ed25519 verify on JVM: median=%.3f ms (n=%d)",
                edMedian, edRuns,
            ),
        )
        assertTrue("ML-DSA-44 JVM 验签中位数异常（${pqMedian}ms），请检查 BouncyCastle 或设备实现", pqMedian < 500.0)
    }
}
