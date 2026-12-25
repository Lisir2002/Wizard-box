package com.wizard.wmb.vpn

import org.bouncycastle.crypto.generators.SLHDSAKeyPairGenerator
import org.bouncycastle.crypto.params.SLHDSAParameters
import org.bouncycastle.crypto.params.SLHDSAPublicKeyParameters
import org.bouncycastle.crypto.params.SLHDSAKeyGenerationParameters
import org.bouncycastle.crypto.signers.SLHDSASigner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Locale

/**
 * 阶段 3 的 SLH-DSA 可复现核验与 JVM 基准。
 *
 * 这里只验证 BouncyCastle 1.86 的低层签名器、参数尺寸与耗时基线，不接入生产验签路径；
 * 评估结论见 docs/slh-dsa-evaluation.md。
 */
class SlhDsaEvaluationTest {

    private inline fun timedNanos(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return System.nanoTime() - start
    }

    @Test
    fun SLH_DSA_SHA2_192s验证与耗时基线() {
        val params = SLHDSAParameters.sha2_192s
        val message = (
            "WMB-MANIFEST-V2\narchive\narchive-anchor.json\n" +
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\n"
            ).toByteArray(Charsets.UTF_8)

        val keyStart = System.nanoTime()
        val generator = SLHDSAKeyPairGenerator()
        generator.init(SLHDSAKeyGenerationParameters(SecureRandom(), params))
        val pair = generator.generateKeyPair()
        val keygenMs = (System.nanoTime() - keyStart) / 1_000_000.0

        val publicKey = pair.public as SLHDSAPublicKeyParameters
        val publicEncoded = publicKey.encoded
        assertEquals("SLH-DSA-SHA2-192s 公钥长度", 48, publicEncoded.size)

        val signer = SLHDSASigner()
        signer.init(true, pair.private)
        val signStart = System.nanoTime()
        val signature = signer.generateSignature(message)
        val signMs = (System.nanoTime() - signStart) / 1_000_000.0
        assertEquals("SLH-DSA-SHA2-192s 签名长度", 16224, signature.size)

        fun verify(sig: ByteArray): Boolean {
            val verifier = SLHDSASigner()
            verifier.init(false, pair.public)
            return verifier.verifySignature(message, sig)
        }

        repeat(3) { assertTrue(verify(signature)) }
        assertFalse("篡改 SLH-DSA 签名必须失败", verify(signature.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }))

        val runs = 15
        val times = List(runs) {
            var ok = false
            timedNanos { ok = verify(signature) }.also { assertTrue(ok) }
        }.sorted()
        val median = times[times.size / 2] / 1_000_000.0
        val p95 = times[(times.size * 95 / 100).coerceAtMost(times.lastIndex)] / 1_000_000.0
        println(
            String.format(
                Locale.US,
                "[benchmark] SLH-DSA-SHA2-192s on JVM: keygen=%.1f ms, sign=%.1f ms, verify_median=%.3f ms, verify_p95=%.3f ms (n=%d)",
                keygenMs, signMs, median, p95, runs,
            ),
        )
        assertTrue("SLH-DSA-192s JVM 验签中位数异常（${median}ms）", median < 500.0)
    }
}
