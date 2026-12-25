package com.wizard.wmb.vpn

/**
 * 内核组件发布信息。
 *
 * VPN 核心动态库与 Geo 规则数据不进安装包，按这份清单打成一个压缩包按需下载；
 * 清单拉不到时按内置版本下载，下载后逐个文件核对大小与 SHA-256。
 */
object KernelManifest {

    const val LIB_CLASH = "libclash.so"
    const val LIB_BRIDGE = "libbridge.so"
    const val GEO_IP = "geoip.metadb"
    const val GEO_SITE = "GeoSite.dat"
    const val GEO_ASN = "ASN.mmdb"

    val libraryFiles = listOf(LIB_CLASH, LIB_BRIDGE)
    val geoFiles = listOf(GEO_IP, GEO_SITE, GEO_ASN)

    /** 内置版本：清单拉不到时按这份下载 */
    val builtin = KernelPackage(
        tag = "v0.0.1-rc1-kernel",
        url = "https://github.com/Lisir2002/Wizard-box/releases/download/v0.0.1-rc1-kernel/kernel-arm64-v8a-1.0.0.zip",
        bundleSize = 34_118_418L,
        bundleSha256 = "ff0cd302d67dd4f0a2df921d3105d48bfd2b4d401aee523b9e62a7be859ec2cd",
        files = listOf(
            KernelFile(
                name = LIB_CLASH,
                size = 69_342_136L,
                sha256 = "93f75f6df88a83c984972412879cf602b2f4a90226d88dca2c655201ddc51a87",
            ),
            KernelFile(
                name = LIB_BRIDGE,
                size = 23_912L,
                sha256 = "73b0464a7f0c36223d8e0fe3226cd4147cd81653207148253b29a62866fb9391",
            ),
            KernelFile(
                name = GEO_IP,
                size = 8_595_934L,
                sha256 = "2333be7ad9388d607a3b9d5bd2f0e985d940cec0d3213516937f649a2bb25db5",
            ),
            KernelFile(
                name = GEO_SITE,
                size = 4_395_667L,
                sha256 = "d51ea4b4e95075580d6677de1b73c911afc9a76eab0d3a841483c1af0d160f48",
            ),
            KernelFile(
                name = GEO_ASN,
                size = 9_094_343L,
                sha256 = "397f7c0549849a70463779c0710aa17c098ab705d98d0231f97e4cf4127a88c8",
            ),
        ),
    )

    /** 版本清单地址，按顺序尝试，直到拿到一份可用的 */
    val manifestUrls = listOf(
        "https://raw.githubusercontent.com/Lisir2002/Wizard-box/main/kernel.json",
        "https://github.com/Lisir2002/Wizard-box/raw/main/kernel.json",
    )

    /**
     * GitHub 前缀代理：把原始地址整段接在后面即可。
     * 代理站由社区维护，能看到请求的地址与访问来源，可在设置里关闭；
     * 可用性会变，内容一律按清单里的校验值核对。
     */
    val mirrors = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://fastgit.cc/",
        "https://ghproxy.imciel.com/",
        "https://tvv.tw/",
        "https://gh-proxy.net/",
    )

    /** 一条地址的全部候选线路：直连排第一，代理兜底；关闭公共镜像时只保留直连 */
    fun candidates(rawUrl: String): List<String> = buildList {
        add(rawUrl)
        if (DownloadMirrors.enabled) mirrors.forEach { add(it + rawUrl) }
    }

    /** 清单的全部候选线路 */
    fun manifestCandidates(): List<String> = manifestUrls.flatMap { candidates(it) }
}
