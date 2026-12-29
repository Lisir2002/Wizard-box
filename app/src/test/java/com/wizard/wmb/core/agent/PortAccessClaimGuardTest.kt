package com.wizard.wmb.core.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortAccessClaimGuardTest {

    @Test
    fun `拦截截图中的宿主机 hostfwd 过时结论`() {
        val reply = """
            VM 内一切正常。手机访问仍需宿主机配置 hostfwd 端口转发，那一步在虚拟机内部无法完成。
        """.trimIndent()
        assertTrue(PortAccessClaimGuard.claimsManualHostfwd(reply))
    }

    @Test
    fun `拦截要求用户修改 QEMU 启动参数的结论`() {
        assertTrue(
            PortAccessClaimGuard.claimsManualHostfwd(
                "手机要访问还得在宿主机 QEMU 启动参数里添加 hostfwd=tcp::8080-:80，需要用户手动操作。",
            ),
        )
        assertTrue(
            PortAccessClaimGuard.claimsManualHostfwd("手机访问需要你配置 QEMU 的端口转发后才能打开。"),
        )
    }

    @Test
    fun `不拦截明确否定和已给出自动映射地址的回复`() {
        assertFalse(
            PortAccessClaimGuard.claimsManualHostfwd(
                "不需要宿主机配置 hostfwd，应用已自动映射，手机直接访问 http://127.0.0.1:8080/ 即可。",
            ),
        )
        assertFalse(
            PortAccessClaimGuard.claimsManualHostfwd(
                "PHP 博客已启动，手机访问地址是 http://127.0.0.1:8080/，打开即可，无需你操作。",
            ),
        )
    }

    @Test
    fun `代码块里的 hostfwd 教程不作为最终结论拦截`() {
        val reply = """
            示例配置如下：
            ```sh
            -netdev user,id=net0,hostfwd=tcp::8080-:80
            ```
            服务已在虚拟机内正常运行。
        """.trimIndent()
        assertFalse(PortAccessClaimGuard.claimsManualHostfwd(reply))
    }
}
