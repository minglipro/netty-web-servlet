
plugins {
	kotlin("kapt")
}

group = "com.mingliqiye.web.netty.spring4"
description = "Spring Boot 4 嵌入式 Netty Servlet 容器 starter：自动配置 NettyServletWebServerFactory 替代 Tomcat"

dependencies {
	api(project(":netty-server-servlet6"))
	api("org.springframework.boot:spring-boot-web-server:4.0.0")
	api("org.springframework.boot:spring-boot-autoconfigure:4.0.0")
	kapt("org.springframework.boot:spring-boot-configuration-processor:4.0.0")
	testImplementation("org.springframework.boot:spring-boot-starter-test:4.0.0")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc:4.0.0")
	testImplementation("org.springframework.boot:spring-boot-starter-websocket:4.0.0")
}

kapt {
	arguments {
		// 让配置处理器把 additional metadata 与生成的 spring-configuration-metadata.json 合并
		arg(
			"org.springframework.boot.configurationprocessor.additionalMetadataLocations",
			layout.projectDirectory.dir("src/main/resources").asFile.absolutePath,
		)
	}
}

configurations.testImplementation {
	exclude(group = "org.springframework.boot", module = "spring-boot-starter-tomcat")
	exclude(group = "org.springframework.boot", module = "spring-boot-tomcat")
	exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
}

tasks.named<Test>("test") {
	// 自签证书无 SAN，JDK HttpClient 主机名校验在类加载时静态读取该属性，须在 JVM 启动参数设置
	systemProperty("jdk.internal.httpclient.disableHostnameVerification", "true")
	// kapt 生成的配置元数据位于 build/tmp/kapt3/classes/main，默认不在测试 classpath 上；
	// 显式加入以便 ConfigurationMetadataTest 校验 IDE 提示所需的 META-INF/spring-configuration-metadata.json
	classpath += files(layout.buildDirectory.dir("tmp/kapt3/classes/main"))
}
