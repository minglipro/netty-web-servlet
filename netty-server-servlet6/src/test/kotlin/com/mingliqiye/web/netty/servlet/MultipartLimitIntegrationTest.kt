package com.mingliqiye.web.netty.servlet

import com.mingliqiye.web.netty.servlet.config.ServletServerConfig
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * multipart 上限接线与请求体挂死回归测试（servlet6 容器 → netty-server 流式层）。
 *
 * 覆盖三类问题：
 * 1. 非 multipart 请求超过 [ServletServerConfig.maxRequestSize]：必须快速返回 413，不能挂起；
 * 2. multipart 请求使用 [ServletServerConfig.multipartMaxRequestSize]：总请求体超过 maxRequestSize
 *    但在 multipart 上限内的上传必须成功；
 * 3. 客户端传一半断开：阻塞中的 body 读必须被唤醒，请求槽位 5s 内释放且服务器仍可用。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultipartLimitIntegrationTest {
	private val timeout: Duration = Duration.ofSeconds(5)
	private lateinit var server: NettyServletServer
	private lateinit var client: HttpClient
	private val base: String get() = "http://127.0.0.1:${server.port}"

	@BeforeAll
	fun setup() {
		server = NettyServletServer(
			ServletServerConfig(
				port = 0,
				maxRequestSize = 64 * 1024,
				multipartMaxFileSize = 8L * 1024 * 1024,
				multipartMaxRequestSize = 8L * 1024 * 1024,
			)
		)
		server.addServlet("echo", object : HttpServlet() {
			override fun doPost(req: HttpServletRequest, resp: HttpServletResponse) {
				resp.contentType = "text/plain;charset=UTF-8"
				val bytes = req.inputStream.readBytes()
				resp.writer.write("size=${bytes.size}")
			}
		}, "/echo")
		server.addServlet("upload", object : HttpServlet() {
			override fun doPost(req: HttpServletRequest, resp: HttpServletResponse) {
				val part = req.parts.first { it.name == "file" }
				resp.contentType = "text/plain;charset=UTF-8"
				resp.writer.write("size=${part.size}")
			}
		}, "/upload")
		server.startServer()
		client = HttpClient.newBuilder().connectTimeout(timeout).build()
	}

	@AfterAll
	fun teardown() {
		server.stopServer()
	}

	private fun post(path: String, body: ByteArray, contentType: String): HttpResponse<String> =
		client.send(
			HttpRequest.newBuilder(URI.create("$base$path"))
				.timeout(timeout)
				.header("Content-Type", contentType)
				.POST(HttpRequest.BodyPublishers.ofByteArray(body))
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)

	/** 轮询在途请求数归零：客户端断开后请求槽位必须被释放，5s 内未释放即失败。 */
	private fun awaitActiveRequestsZero(timeout: Duration): Boolean {
		val deadline = System.nanoTime() + timeout.toNanos()
		while (System.nanoTime() < deadline) {
			if (server.container.activeRequests == 0) return true
			Thread.sleep(20)
		}
		return server.container.activeRequests == 0
	}

	@Test
	fun `oversized non-multipart body returns 413 without hanging`() {
		// 128KB > maxRequestSize(64KB)：流式层先拦下并回 413；若挂起会命中 HttpRequest.timeout(5s)
		val payload = ByteArray(128 * 1024) { 'a'.code.toByte() }
		val resp = post("/echo", payload, "text/plain")
		assertEquals(413, resp.statusCode())
	}

	@Test
	fun `multipart upload uses multipartMaxRequestSize limits`() {
		val boundary = "----MultipartLimitBoundary"
		val payload = ByteArray(2 * 1024 * 1024) { 1 }
		val prefix = (
			"--$boundary\r\n" +
				"Content-Disposition: form-data; name=\"file\"; filename=\"big.bin\"\r\n" +
				"Content-Type: application/octet-stream\r\n\r\n"
			).toByteArray(Charsets.US_ASCII)
		// 用 ByteArrayOutputStream 拼接完整 multipart body（headers 严格 \r\n）
		val body = ByteArrayOutputStream().apply {
			write(prefix)
			write(payload)
			write("\r\n--$boundary--\r\n".toByteArray(Charsets.US_ASCII))
		}.toByteArray()
		// 总请求体 > maxRequestSize(64KB) 但 < multipartMaxRequestSize(8MB)：必须成功而不是 413
		val resp = post("/upload", body, "multipart/form-data; boundary=$boundary")
		assertEquals(200, resp.statusCode())
		assertEquals("size=${payload.size}", resp.body())
	}

	@Test
	fun `client abort wakes blocked body reads and releases request slot`() {
		Socket("127.0.0.1", server.port).use { socket ->
			val out = socket.getOutputStream()
			out.write(
				(
					"POST /echo HTTP/1.1\r\n" +
						"Host: 127.0.0.1\r\n" +
						"Content-Type: text/plain\r\n" +
						"Content-Length: 1000000\r\n\r\n"
					).toByteArray(Charsets.US_ASCII)
			)
			out.write(ByteArray(10))
			out.flush()
		}
		// 给服务端一点调度窗口，让该请求先进入容器（activeRequests 置 1）再被断连唤醒
		Thread.sleep(200)
		assertTrue(
			awaitActiveRequestsZero(timeout),
			"client abort should release the request slot within 5s " +
				"(activeRequests=${server.container.activeRequests})",
		)

		// 服务仍可用：后续正常请求应返回 200
		val resp = post("/echo", "ping".toByteArray(Charsets.US_ASCII), "text/plain")
		assertEquals(200, resp.statusCode())
		assertEquals("size=4", resp.body())
	}
}
