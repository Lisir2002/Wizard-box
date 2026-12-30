package com.wizard.wmb.apple

import java.util.Locale

/**
 * iDroid 实验环境的纯逻辑契约：包名、官方地址、设备条件判定。
 *
 * 这里的判定只用于 MagicBox 内的前置提示，最终兼容性仍以内置 iDroid 的首次配置向导为准。
 * 运行环境已编入本 APK，运行在独立的 :idroid 进程中，与 QEMU/Alpine 虚拟机进程树分离。
 */
object IDroidEnvironment {
    /** 内置 iDroid 0.14.0 Android 端与原生运行库（GPL-3.0-or-later），包内进程后缀 :idroid。 */
    const val IDROID_VERSION = "0.14.0"
    const val INTERNAL_PROCESS = ":idroid"
    const val WATCH_PROCESS = ":idroid_watch"
    const val DATA_DIR = "files/apple"
    const val SOURCE_CODE = "https://github.com/tiann/iDroid"

    const val MIN_ANDROID_API = 30

    // Android 的 totalMem 会小于市场标称容量：6 GB 机型通常约 5.6–6.2e9 字节，8 GB 机型约 7.2–8.2e9。
    const val RAM_4GB_THRESHOLD_BYTES = 3_500_000_000L
    const val RAM_6GB_THRESHOLD_BYTES = 5_500_000_000L
    const val RAM_8GB_THRESHOLD_BYTES = 7_200_000_000L

    // iDroid 官方要求 iOS 约 50 GB 可用空间；手机里已有 IPSW 文件时约 39 GB 即可。
    const val STORAGE_REQUIRED_BYTES = 50_000_000_000L
    const val STORAGE_LOCAL_IPSW_BYTES = 39_000_000_000L

    fun evaluate(profile: DeviceProfile): IDroidReadiness {
        val items = listOf(
            androidItem(profile),
            architectureItem(profile),
            kernelItem(profile.kernelVersionRaw),
            memoryItem(profile.totalRamBytes),
            storageItem(profile.availableStorageBytes),
            gpuItem(),
        )
        return IDroidReadiness(items)
    }

    /** 从 `6.1.75-android14-11-g...` 这类内核版本串取主、次版本号。 */
    fun parseKernelVersion(raw: String?): KernelVersion? {
        val match = KERNEL_VERSION.find(raw?.trim().orEmpty()) ?: return null
        return KernelVersion(
            major = match.groupValues[1].toIntOrNull() ?: return null,
            minor = match.groupValues[2].toIntOrNull() ?: return null,
        )
    }

    fun formatGb(bytes: Long): String {
        if (bytes <= 0L) return "未知"
        return String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
    }

    private fun androidItem(profile: DeviceProfile): ReadinessItem {
        val version = profile.androidRelease.trim().ifEmpty { "?" }
        val ready = profile.androidApi >= MIN_ANDROID_API
        return ReadinessItem(
            id = "android",
            title = "Android 版本",
            actual = "Android $version（API ${profile.androidApi}）",
            requirement = "Android 11 及以上（API 30+）",
            detail = if (ready) {
                "满足系统版本要求。"
            } else {
                "iDroid 官方要求 Android 11 及以上。"
            },
            level = if (ready) ReadinessLevel.READY else ReadinessLevel.BLOCKED,
        )
    }

    private fun architectureItem(profile: DeviceProfile): ReadinessItem {
        val abis = profile.supportedAbis.filter { it.isNotBlank() }
        val ready = abis.any { it == "arm64-v8a" }
        return ReadinessItem(
            id = "architecture",
            title = "处理器架构",
            actual = if (abis.isEmpty()) "未知" else abis.joinToString(" / "),
            requirement = "arm64-v8a 且支持 LSE 原子指令",
            detail = if (ready) {
                "已检测到 arm64-v8a；是否支持 LSE 原子指令由 iDroid 首次启动向导复核，Cortex-A53/A73 等老核心不支持。"
            } else {
                "需要 arm64-v8a 处理器，当前设备不满足。"
            },
            level = if (ready) ReadinessLevel.READY else ReadinessLevel.BLOCKED,
        )
    }

    private fun kernelItem(raw: String): ReadinessItem {
        val text = raw.trim()
        val version = parseKernelVersion(text)
        val base = ReadinessItem(
            id = "kernel",
            title = "内核版本",
            actual = text.ifEmpty { "未知" },
            requirement = "Linux 5.13+；或 5.10 含 PAC 密钥控制回移；无 PAuth 时 4.19+",
            detail = "",
            level = ReadinessLevel.UNKNOWN,
        )
        if (version == null) {
            return base.copy(
                detail = "无法读取内核版本，请以 iDroid 首次启动向导的检测结果为准。",
            )
        }
        return when {
            version.major > 5 || (version.major == 5 && version.minor >= 13) -> base.copy(
                detail = "满足 Linux 5.13+ 基线。",
                level = ReadinessLevel.READY,
            )

            version.major == 5 && version.minor == 10 -> base.copy(
                detail = "5.10 内核需要厂商回移 PAC 密钥控制（Android 5.10 GKI 通常已具备），由 iDroid 向导复核。",
                level = ReadinessLevel.CHECK,
            )

            version.major == 5 && version.minor >= 11 -> base.copy(
                detail = "5.11–5.12 仅处理器不支持 PAuth 时可能可用，由 iDroid 向导复核。",
                level = ReadinessLevel.CHECK,
            )

            version.major == 5 -> base.copy(
                detail = "低于 5.10 的内核仅在处理器不支持 PAuth 时可能可用，由 iDroid 向导复核。",
                level = ReadinessLevel.CHECK,
            )

            version.major == 4 && version.minor >= 19 -> base.copy(
                detail = "4.19+ 仅处理器不支持 PAuth 时可能可用，由 iDroid 向导复核。",
                level = ReadinessLevel.CHECK,
            )

            else -> base.copy(
                detail = "低于 iDroid 的最低内核要求，应用无法自行升级系统内核。",
                level = ReadinessLevel.BLOCKED,
            )
        }
    }

    private fun memoryItem(totalRamBytes: Long): ReadinessItem {
        val actual = formatGb(totalRamBytes)
        return when {
            totalRamBytes <= 0L -> ReadinessItem(
                id = "memory",
                title = "内存",
                actual = "未知",
                requirement = "6 GB 起步，8 GB 推荐，4 GB 仅实验性支持",
                detail = "无法读取物理内存大小，请以 iDroid 向导检测结果为准。",
                level = ReadinessLevel.UNKNOWN,
            )

            totalRamBytes >= RAM_8GB_THRESHOLD_BYTES -> ReadinessItem(
                id = "memory",
                title = "内存",
                actual = actual,
                requirement = "6 GB 起步，8 GB 推荐，4 GB 仅实验性支持",
                detail = "达到 8 GB 推荐配置。",
                level = ReadinessLevel.READY,
            )

            totalRamBytes >= RAM_6GB_THRESHOLD_BYTES -> ReadinessItem(
                id = "memory",
                title = "内存",
                actual = actual,
                requirement = "6 GB 起步，8 GB 推荐，4 GB 仅实验性支持",
                detail = "达到 6 GB 起步配置；8 GB 更稳定。",
                level = ReadinessLevel.READY,
            )

            totalRamBytes >= RAM_4GB_THRESHOLD_BYTES -> ReadinessItem(
                id = "memory",
                title = "内存",
                actual = actual,
                requirement = "6 GB 起步，8 GB 推荐，4 GB 仅实验性支持",
                detail = "4 GB 仅实验性支持，内存不足时 Android 可能终止 iDroid；建议开启内存扩展。",
                level = ReadinessLevel.CHECK,
            )

            else -> ReadinessItem(
                id = "memory",
                title = "内存",
                actual = actual,
                requirement = "6 GB 起步，8 GB 推荐，4 GB 仅实验性支持",
                detail = "低于 4 GB 实验性门槛，无法稳定运行 iOS。",
                level = ReadinessLevel.BLOCKED,
            )
        }
    }

    private fun storageItem(availableBytes: Long): ReadinessItem {
        val requirement = "iOS 约 50 GB 可用空间；已有本地 IPSW 时约 39 GB"
        return when {
            availableBytes <= 0L -> ReadinessItem(
                id = "storage",
                title = "可用存储",
                actual = "未知",
                requirement = requirement,
                detail = "无法读取可用存储空间，请预留足够空间后以 iDroid 向导检测结果为准。",
                level = ReadinessLevel.UNKNOWN,
            )

            availableBytes >= STORAGE_REQUIRED_BYTES -> ReadinessItem(
                id = "storage",
                title = "可用存储",
                actual = formatGb(availableBytes),
                requirement = requirement,
                detail = "满足 iOS 约 50 GB 的下载与准备空间要求。",
                level = ReadinessLevel.READY,
            )

            availableBytes >= STORAGE_LOCAL_IPSW_BYTES -> ReadinessItem(
                id = "storage",
                title = "可用存储",
                actual = formatGb(availableBytes),
                requirement = requirement,
                detail = "不足 50 GB；如果手机里已有本地 IPSW 文件，约 39 GB 即可，可在 iDroid 向导中选择本地固件。",
                level = ReadinessLevel.CHECK,
            )

            else -> ReadinessItem(
                id = "storage",
                title = "可用存储",
                actual = formatGb(availableBytes),
                requirement = requirement,
                detail = "低于约 39 GB 的最低可用空间，无法准备 iOS 固件。",
                level = ReadinessLevel.BLOCKED,
            )
        }
    }

    private fun gpuItem(): ReadinessItem = ReadinessItem(
        id = "gpu",
        title = "GPU 渲染",
        actual = "由内置向导检测",
        requirement = "Android 11+ 且 GPU 受支持（多数 Adreno，部分 Mali、PowerVR）",
        detail = "MagicBox 无法可靠判断 Vulkan 驱动兼容性；内置 iDroid 首次配置向导会逐项检查。不支持硬件渲染时只能选择很慢的 CPU 渲染。",
        level = ReadinessLevel.UNKNOWN,
    )

    private val KERNEL_VERSION = Regex("""(\d+)\.(\d+)""")
}

data class DeviceProfile(
    val androidApi: Int,
    val androidRelease: String,
    val supportedAbis: List<String>,
    val totalRamBytes: Long,
    val availableStorageBytes: Long,
    val kernelVersionRaw: String,
)

data class KernelVersion(val major: Int, val minor: Int)

enum class ReadinessLevel { READY, CHECK, BLOCKED, UNKNOWN }

data class ReadinessItem(
    val id: String,
    val title: String,
    val actual: String,
    val requirement: String,
    val detail: String,
    val level: ReadinessLevel,
)

data class IDroidReadiness(val items: List<ReadinessItem>) {
    val blockers: Int get() = items.count { it.level == ReadinessLevel.BLOCKED }
    val checks: Int get() = items.count { it.level == ReadinessLevel.CHECK }
    val canAttempt: Boolean get() = blockers == 0

    val summary: String
        get() = when {
            blockers > 0 -> "有 $blockers 项不满足，可能无法运行"
            checks > 0 -> "有 $checks 项需确认，可继续尝试"
            else -> "基础条件满足，最终以 iDroid 向导为准"
        }
}