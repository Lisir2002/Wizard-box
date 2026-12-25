package com.wizard.wmb.vpn

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DataPlaneProbeTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `204 响应判定为数据面通过`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        val result = DataPlaneProbe.probe(server.url("/generate_204").toString())
        assertTrue(result.ok)
        assertEquals(204, result.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `非 204 响应判定为数据面失败并带上状态码`() = runTest {
        server.enqueue(MockResponse().setResponseCode(502))
        val result = DataPlaneProbe.probe(server.url("/generate_204").toString())
        assertFalse(result.ok)
        assertEquals(502, result.code)
        assertEquals("HTTP 502", result.error)
    }
}
