package com.hxy.codeforge.core

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `/api/search`（API.md 2.8）的解析、空结果与请求失败回归。 */
class KernelApiSearchTest {

    /**
     * 最小本地 HTTP 服务：只用 JDK 标准 ServerSocket（Android 单测编译环境没有 jdk.httpserver）。
     * 每个连接只处理一个请求并带 `Connection: close`，足够覆盖 KernelApi 的握手 + 搜索请求。
     */
    private class TinyHttpServer(private val responder: (String) -> Pair<Int, String>) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort

        @Volatile
        var lastRequestLine: String = ""

        private val worker = Thread {
            try {
                while (!socket.isClosed) {
                    socket.accept().use { client ->
                        client.soTimeout = 3000
                        val input = client.getInputStream()
                        val reader = input.bufferedReader(Charsets.UTF_8)
                        val requestLine = reader.readLine() ?: return@use
                        lastRequestLine = requestLine
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val (status, body) = responder(path)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val head = "HTTP/1.1 $status OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        val out = client.getOutputStream()
                        out.write(head.toByteArray(Charsets.UTF_8))
                        out.write(bytes)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                // 关闭 socket 时 accept 抛异常属正常退出
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun close() {
            runCatching { socket.close() }
            worker.interrupt()
        }
    }

    @Test
    fun `解析命中字段并保留可选字段的三态`() {
        val r = parseSearchResponse(
            """{"ok":true,"query":"foo","total":2,"truncated":true,"counts":{"message":1,"file":1},"results":[
                {"type":"message","id":"s1:3","title":"会话标题","subtitle":"项目 · 提问","snippet":"foo 命中片段","workspace":"D:/w","workspace_name":"w","session_id":"s1","seq":3,"role":"user","origin":"steer","archived":false,"updated_at":"2026-12-29T00:00:00Z","score":90},
                {"type":"file","id":"src/foo.kt","title":"foo.kt","subtitle":"src","snippet":"src/foo.kt","path":"src/foo.kt","full_path":"D:/w/src/foo.kt","score":50},
                {"type":"skill","id":"workspace:foo","title":"Foo","skill_name":"foo","enabled":false}
            ]}""",
        )
        assertTrue(r.ok)
        assertEquals("foo", r.query)
        assertEquals(2, r.total)
        assertTrue(r.truncated)
        assertEquals(1, r.counts["message"])
        assertEquals(1, r.counts["file"])
        assertEquals(3, r.results.size)

        val m = r.results[0]
        assertEquals("message", m.type)
        assertEquals("s1:3", m.id)
        assertEquals("s1", m.sessionId)
        assertEquals(3, m.seq)
        assertEquals(false, m.archived)
        assertEquals("steer", m.origin)
        assertEquals(90, m.score)

        val f = r.results[1]
        assertEquals("file", f.type)
        assertEquals("D:/w/src/foo.kt", f.fullPath)
        assertNull(f.seq)
        assertNull(f.archived)
        assertNull(f.enabled)
        assertNull(f.messageCount)

        val s = r.results[2]
        assertEquals("foo", s.skillName)
        assertEquals(false, s.enabled)
    }

    @Test
    fun `空结果与缺字段安全解析`() {
        val empty = parseSearchResponse(
            """{"ok":true,"query":"zzz","total":0,"truncated":false,"counts":{},"results":[]}""",
        )
        assertTrue(empty.ok)
        assertEquals(0, empty.total)
        assertTrue(empty.results.isEmpty())
        assertTrue(empty.counts.isEmpty())

        val missing = parseSearchResponse("""{"ok":true,"query":"zzz"}""")
        assertTrue(missing.results.isEmpty())
        assertEquals(0, missing.total)
    }

    @Test
    fun `ok 为 false 时保留内核错误信息`() {
        val r = parseSearchResponse("""{"ok":false,"error":"搜索失败，请稍后重试"}""")
        assertFalse(r.ok)
        assertEquals("搜索失败，请稍后重试", r.error)
    }

    @Test
    fun `空关键词直接返回 Err 不发请求`() = runBlocking {
        val api = KernelApi("127.0.0.1", 1)
        val r = api.search("   ")
        assertTrue(r is KernelApi.ApiResult.Err)
    }

    @Test
    fun `搜索请求成功带上查询参数并解析结果`() = runBlocking {
        val body = """{"ok":true,"query":"foo bar","total":1,"truncated":false,"counts":{"file":1},"results":[{"type":"file","id":"src/foo.kt","title":"foo.kt","path":"src/foo.kt","score":10}]}"""
        TinyHttpServer { path ->
            if (path.startsWith("/api/search")) 200 to body else 200 to "{}"
        }.use { server ->
            val api = KernelApi("127.0.0.1", server.port)
            val r = api.search("foo bar", types = listOf("file"), workspace = "D:/w", limit = 20)
            assertTrue(r is KernelApi.ApiResult.Ok)
            val value = (r as KernelApi.ApiResult.Ok).value
            assertEquals(1, value.total)
            assertEquals("foo.kt", value.results[0].title)
            assertTrue(server.lastRequestLine.contains("/api/search?q=foo+bar"))
            assertTrue(server.lastRequestLine.contains("types=file"))
            assertTrue(server.lastRequestLine.contains("workspace=D%3A%2Fw"))
            assertTrue(server.lastRequestLine.contains("limit=20"))
        }
    }

    @Test
    fun `搜索请求 HTTP 失败返回 Err`() = runBlocking {
        TinyHttpServer { path ->
            if (path.startsWith("/api/search")) 500 to "{\"error\":\"boom\"}" else 200 to "{}"
        }.use { server ->
            val api = KernelApi("127.0.0.1", server.port)
            val r = api.search("hello")
            assertTrue(r is KernelApi.ApiResult.Err)
            assertTrue((r as KernelApi.ApiResult.Err).message.contains("500"))
        }
    }

    @Test
    fun `搜索响应 ok 为 false 时返回 Err`() = runBlocking {
        TinyHttpServer { path ->
            if (path.startsWith("/api/search")) 200 to "{\"ok\":false,\"error\":\"搜索失败，请稍后重试\"}" else 200 to "{}"
        }.use { server ->
            val api = KernelApi("127.0.0.1", server.port)
            val r = api.search("hello")
            assertTrue(r is KernelApi.ApiResult.Err)
            assertTrue((r as KernelApi.ApiResult.Err).message.contains("搜索失败"))
        }
    }
}
