package com.mingliqiye.web.netty.spring4

import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 校验 `spring-boot-configuration-processor` 生成的配置元数据进入 starter，保证 IDE 能提示 `server.netty.*`。
 */
class ConfigurationMetadataTest {
	@Test
	fun `server netty properties have spring configuration metadata`() {
		val stream = javaClass.getResourceAsStream("/META-INF/spring-configuration-metadata.json")
		assertNotNull(stream, "缺少 spring-configuration-metadata.json，IDE 无法提示 server.netty.* 配置")
		val metadata = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
		assertTrue(metadata.contains("\"server.netty.max-request-size\""))
		assertTrue(metadata.contains("\"server.netty.multipart-max-request-size\""))
		assertTrue(metadata.contains("\"server.netty.transport\""))
		assertTrue(metadata.contains("IO_URING"), "server.netty.transport 缺少枚举值提示")
		assertTrue(metadata.contains("非 multipart 请求体总上限"), "配置项缺少 description")
	}
}
