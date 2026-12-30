package com.wizard.wmb.apple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IDroidEnvironmentTest {
    @Test
    fun modernFlagshipMeetsBaselineRequirements() {
        val readiness = IDroidEnvironment.evaluate(
            profile(
                androidApi = 36,
                kernel = "6.1.75-android14-11-g12345678",
                ram = 8_200_000_000L,
                storage = 60_000_000_000L,
            ),
        )
        assertTrue(readiness.canAttempt)
        assertEquals(0, readiness.blockers)
        assertEquals(0, readiness.checks)
        assertEquals(ReadinessLevel.READY, item(readiness, "android").level)
        assertEquals(ReadinessLevel.READY, item(readiness, "architecture").level)
        assertEquals(ReadinessLevel.READY, item(readiness, "kernel").level)
        assertEquals(ReadinessLevel.READY, item(readiness, "memory").level)
        assertEquals(ReadinessLevel.READY, item(readiness, "storage").level)
        assertEquals(ReadinessLevel.UNKNOWN, item(readiness, "gpu").level)
        assertTrue(readiness.summary.contains("最终以 iDroid 向导为准"))
    }

    @Test
    fun android10IsBlocked() {
        val readiness = IDroidEnvironment.evaluate(profile(androidApi = 29))
        assertFalse(readiness.canAttempt)
        val item = item(readiness, "android")
        assertEquals(ReadinessLevel.BLOCKED, item.level)
        assertTrue(item.detail.contains("Android 11"))
    }

    @Test
    fun nonArm64IsBlocked() {
        val readiness = IDroidEnvironment.evaluate(profile(abis = listOf("x86_64", "x86")))
        assertFalse(readiness.canAttempt)
        assertEquals(ReadinessLevel.BLOCKED, item(readiness, "architecture").level)
    }

    @Test
    fun kernel513IsReadyWhile510And419RequireConfirmation() {
        assertEquals(
            ReadinessLevel.READY,
            item(IDroidEnvironment.evaluate(profile(kernel = "5.13.0-android")), "kernel").level,
        )
        assertEquals(
            ReadinessLevel.CHECK,
            item(IDroidEnvironment.evaluate(profile(kernel = "5.10.218-android12")), "kernel").level,
        )
        assertEquals(
            ReadinessLevel.CHECK,
            item(IDroidEnvironment.evaluate(profile(kernel = "4.19.157-perf")), "kernel").level,
        )
        assertEquals(
            ReadinessLevel.BLOCKED,
            item(IDroidEnvironment.evaluate(profile(kernel = "4.14.180-android")), "kernel").level,
        )
    }

    @Test
    fun kernelParserHandlesAndroidVersionSuffixesAndInvalidInput() {
        assertEquals(KernelVersion(6, 6), IDroidEnvironment.parseKernelVersion("6.6.30-android15-8-gabcd"))
        assertEquals(KernelVersion(5, 10), IDroidEnvironment.parseKernelVersion("5.10.209"))
        assertNull(IDroidEnvironment.parseKernelVersion(""))
        assertNull(IDroidEnvironment.parseKernelVersion("unknown"))
    }

    @Test
    fun ramTiersMatchOfficialGuidance() {
        assertEquals(ReadinessLevel.READY, memoryItem(7_600_000_000L).level)
        assertEquals(ReadinessLevel.READY, memoryItem(5_800_000_000L).level)
        assertEquals(ReadinessLevel.CHECK, memoryItem(3_900_000_000L).level)
        assertEquals(ReadinessLevel.BLOCKED, memoryItem(3_000_000_000L).level)
        assertEquals(ReadinessLevel.UNKNOWN, memoryItem(0L).level)
    }

    @Test
    fun storageTiersCoverLocalIpswPath() {
        assertEquals(ReadinessLevel.READY, storageItem(50_000_000_000L).level)
        assertEquals(ReadinessLevel.CHECK, storageItem(45_000_000_000L).level)
        assertEquals(ReadinessLevel.CHECK, storageItem(39_000_000_000L).level)
        assertEquals(ReadinessLevel.BLOCKED, storageItem(38_900_000_000L).level)
        assertEquals(ReadinessLevel.UNKNOWN, storageItem(0L).level)
        assertTrue(storageItem(45_000_000_000L).detail.contains("IPSW"))
    }

    @Test
    fun blockersAndChecksAreCountedInSummary() {
        val readiness = IDroidEnvironment.evaluate(
            profile(
                androidApi = 28,
                kernel = "5.10.100",
                ram = 4_000_000_000L,
                storage = 45_000_000_000L,
            ),
        )
        assertFalse(readiness.canAttempt)
        assertEquals(1, readiness.blockers)
        assertEquals(3, readiness.checks)
        assertTrue(readiness.summary.contains("1 项不满足"))
    }

    private fun profile(
        androidApi: Int = 36,
        abis: List<String> = listOf("arm64-v8a"),
        kernel: String = "6.1.0",
        ram: Long = 8_000_000_000L,
        storage: Long = 60_000_000_000L,
    ) = DeviceProfile(
        androidApi = androidApi,
        androidRelease = if (androidApi >= 30) "16" else "10",
        supportedAbis = abis,
        totalRamBytes = ram,
        availableStorageBytes = storage,
        kernelVersionRaw = kernel,
    )

    private fun memoryItem(ram: Long): ReadinessItem =
        item(IDroidEnvironment.evaluate(profile(ram = ram)), "memory")

    private fun storageItem(storage: Long): ReadinessItem =
        item(IDroidEnvironment.evaluate(profile(storage = storage)), "storage")

    private fun item(readiness: IDroidReadiness, id: String): ReadinessItem {
        val found = readiness.items.firstOrNull { it.id == id }
        assertNotNull("missing readiness item $id", found)
        return found!!
    }
}