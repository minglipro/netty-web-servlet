# Changelog

本文件记录 `netty-web-servlet` 各版本的变更。格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

---

## [0.0.7] - 2026-12-11

本版本为 Spring Boot starter 补齐 `server.netty.*` 的配置元数据：IDE 可直接补全属性、显示默认值与中文描述，并提示 `server.netty.transport` 的枚举值。全仓 **153 个自动化测试全绿**（5 模块，0 失败 / 0 跳过），**无破坏性 API 变更**。

### 新增

- starter 接入 `spring-boot-configuration-processor`（kotlin-kapt），构建期生成 `META-INF/spring-configuration-metadata.json`。
- 新增 `META-INF/additional-spring-configuration-metadata.json`：为 13 个 `server.netty.*` 配置项补充中文 `description` 与 `defaultValue`，并为 `server.netty.transport` 提供 `IO_URING` / `EPOLL` / `KQUEUE` / `NIO` 的枚举值提示。
- 新增 `ConfigurationMetadataTest` 回归用例，校验打包进 starter 的元数据包含上述属性、默认值、描述与提示。

### 变更

- starter 构建新增 `kotlin("kapt")` 与配置处理器依赖（`kapt` scope，不进入运行时依赖）。
- starter 测试 classpath 显式包含 kapt 生成元数据目录 `build/tmp/kapt3/classes/main`（仅测试用）。
- 文档：README 3.3 补充 IDE 提示说明，更新测试统计与 0.0.7 版本坐标。

## [0.0.6] - 2026-12-08

本版本修复 multipart 上传超过流式请求体上限（默认 1 MB）后请求永久挂死的问题，并补齐 multipart 独立上限与客户端断连唤醒。全仓 **152 个自动化测试全绿**（5 模块，0 失败 / 0 跳过），**无破坏性 API 变更**。

### 修复

- **请求体超限后永久挂死**：`RequestBody.fail()` 之前只向阻塞队列投递**一次**异常，消费方第二次读取（fileupload2 在 `ItemInputStream.close()` 里二次读取以跳到 boundary）就永久阻塞在 `queue.take()`；客户端不再发送数据，`finish()` / `abandon()` 也不会触发，线程、请求槽位与连接永久泄漏。现在失败状态粘住：异常重新入队，后续每次读取都立即抛出 `IOException(cause=BodyTooLargeException)`；队列被 `abandon()` 清空后由 `failure` 标志兜底，不再进入阻塞 `take()`。超限请求现在快速返回 **413** 并释放资源，`abandon()` 也会重新入队失败/EOF 唤醒仍在阻塞的读线程。
- **multipart 请求上限未生效**：`ServletServerConfig.multipartMaxRequestSize`（默认 10 MiB）之前只在 fileupload2 的 Servlet `MultipartConfig` 生效，而流式层对所有请求一律使用 `maxRequestSize`（默认 1 MiB），导致 1 MiB 以上的 multipart 请求在进入解析前就被拒绝/挂死。现在流式管线按请求 `Content-Type` 选择上限：`multipart/*` 用 `multipartMaxRequestSize`，其余仍用 `maxRequestSize`；`NettyServerConfig` 新增 `multipartMaxRequestSize` 并贯通 `NettyServletServer` 与 Spring Boot starter。单文件上限仍由 fileupload2 的 `fileSizeMax`（`multipartMaxFileSize` / 每 Servlet `MultipartConfig`）独立控制。
- **客户端传一半断开不唤醒读线程**：`StreamingWebHandler` 新增 `channelInactive`，并在 `exceptionCaught` 中把异常传给 `RequestBody.fail(...)`；客户端中断连接时，阻塞中的 body 读取立即失败，请求槽位及时释放，不再永久占用线程。

### 变更

- `NettyServerConfig` 新增 `multipartMaxRequestSize: Long = 10 MiB`；`maxRequestSize` 语义收窄为“非 multipart 请求体上限”。
- 新增回归用例 `MultipartLimitIntegrationTest`（3 条）：超限非 multipart 快速 413、2 MB multipart 在 64 KB `maxRequestSize` 下仍成功、客户端半途断开后请求槽位 5 s 内释放且服务可用。全仓 **152 个测试**全绿。
- 文档：README 更新配置表、流式请求体说明、测试统计与版本坐标。

### 说明

- 客户端半开连接下的**读取超时**（修复方案 P2 的建议项）未在本版本实现，避免给慢速上传引入误杀；正常断连唤醒已覆盖。
- P3（解析 multipart 时不在持锁状态下做网络 IO）未改动，`getParameter` / `getParts` 的并发语义保持现状。

## [0.0.5] - 2026-12-07

本轮集中修复 Servlet / WebSocket 容器的协议一致性与线程模型问题：multipart 表单字段与 `Part` 语义、异步完成与超时、响应头与缓冲重置、路由优先级、WebSocket 回调线程。全仓 **149 个自动化测试全绿**（5 模块，0 失败 / 0 跳过），**无破坏性 API 变更**。

### 变更

- **WebSocket 端点回调改为工作线程串行执行**：`onOpen` / `onMessage`（Whole/Partial）/ `onPong` / `onError` / `onClose` 之前直接运行在 Netty 事件循环线程上，回调里任何阻塞操作（JDBC、Redis、文件 IO）都会卡住该连接的 I/O 线程，并波及同一 EventLoop 上的其他连接。现通过新增的 `SerialExecutor` 把回调投递到 `Dispatchers.IO` 工作线程执行，同时保证**同一会话内严格按提交顺序**（`onOpen` 先于首条消息、`onClose` 排在已入队消息之后）；跨会话互不阻塞。新增回归用例 `endpoint callbacks run off the event loop and keep message order`（断言回调线程名不含 `EventLoop` 且 20 条消息保序）。

### 修复

- **multipart 表单字段未作为 `Part` 暴露**：`getParts()` / `getPart(name)` 之前只返回文件字段，普通文本字段仅并入请求参数，导致 Spring MVC 的 `@RequestPart("text")` 一律抛 `MissingServletRequestPartException`（接口表现为 400 `Required part 'xxx' is not present.`）。现按 Jakarta Servlet 规范把表单字段包装为新增的 `FormFieldPart`（`getSubmittedFileName()` 返回 `null`、内容可读、`write()` 可落盘）与其他 part 一并返回；`getParameter()` / `getParameterMap()` 行为保持不变。新增回归用例 `multipart form field is exposed as Part`。
- **异步完成后响应被写两次**：`handle()` 依据 `isAsyncStarted` 判断是否写响应，而 `AsyncContextImpl.complete()` 已写过并把 `asyncContext` 置空。现改用不可逆的 `_asyncEverStarted` 判据，并把 `complete()` 的幂等守卫改为 `AtomicBoolean.compareAndSet`；同步完成、后台完成、超时三条路径都只写一次、只收尾一次。
- **未捕获 `Error` 导致连接悬挂**：`handle()` 由 `catch (Exception)` 改为 `catch (Throwable)`，收尾（`requestDestroyed` / `body.abandon()` / 在途计数递减）移入 `finally`，保证异常路径也释放资源。
- **`AsyncContext.setTimeout()` 不重排定时器**：`setTimeout` 现在取消旧任务并按新值重新调度；`timeout <= 0`（规范=不超时）只撤销不登记，`getTimeout()` 与实际计时一致。
- **响应 `Content-Length` 与实际字节数不符**：缓冲输出一律以实际字节数覆盖，并在不符时记录告警、强制 `Connection: close`，避免客户端按错误长度读取造成响应串包；HEAD 请求保持原语义不校验。
- **`reset()` / `resetBuffer()` / `sendError()` 不丢弃 writer 的字符缓冲**：新增 `discardBufferedChars()`，被丢弃的内容不会在错误页或 `forward` 目标响应前被追加输出。
- **`flushBuffer()` 不检查 `committed`**：`sendError` / `sendRedirect` 之后调用 `flush()` 不再提前写出响应头。
- **响应头缺少 charset**：发送前把 `setCharacterEncoding` 的值追加进 `Content-Type`（已包含 `charset=` 时不重复），修复中文乱码。
- **`sendRedirect` 未把相对路径转绝对 URL**：按规范用 scheme/serverName/serverPort/contextPath 补全；`http://`、`https://`、`//` 开头原样保留。
- **multipart 表单字段依赖调用顺序**：`getParameter()` 现在也会触发 multipart 解析并合并表单字段，无论先调 `getParameter` 还是 `getParts` 结果一致，body 只读一次。
- **路由使用解码后的路径**：改用 `rawPath()` 路由，`%3B` / `%2F` 不再被误当路径参数或分段符；`getRequestURI()` 返回编码形态，`servletPath` / `pathInfo` 按规范解码后暴露。
- **默认映射 `/` 抢在 `/*` 前面**：`matchServlet` 的精确匹配阶段排除 `"/"`、`*.ext`、`prefix/*`，`"/"` 只在默认映射阶段参与，恢复规范优先级。
- **WebSocket 升级绕过安全约束**：升级前执行 BASIC 认证与声明式约束校验（拒绝时 401/403）；`/*` 上的 Filter 仍不参与握手（KDoc 已注明取舍）。
- **`forward` / async dispatch 目标带 query 时 404**：分发前拆分路径与 query，只用路径路由，query 回填 `_dispatchUri` 供参数解析使用。
- **`getInputStream()` / `getReader()` 无互斥与缓存**：二者互斥（混用抛 `IllegalStateException`），重复调用返回同一实例。
- **`setCharacterEncoding` 在参数已解析后抛异常**：改为静默忽略（规范只要求无效果）。
- **`parameters` / `parts` 缓存并发不安全**：加锁 + `@Volatile` + 双重检查，保证多线程下只解析一次。
- **`Part.write()` 忽略 `MultipartConfig.location`**：相对路径解析到该目录，拒绝绝对路径与 `..`；`cleanupMultipart()` 在请求结束时清理 multipart 临时文件。
- **`getServerName()` / `getServerPort()` 解析 IPv6 Host 错误**：支持 `[v6]:port` / `host:port` / 无端口三种形态。
- **`getDateHeader` 只支持 RFC 1123**：现在支持 RFC 1123（含单位数日期）/ RFC 850 / asctime 三种 HTTP-date。
- 新增 6 条回归用例覆盖上述行为（`multipart parameter is available before getParts is called`、`async complete writes the response exactly once`、`mismatched content length does not poison the connection`、`resetBuffer discards writer buffered characters`、`response charset is written into content type`、`forward target with query string keeps parameters`），并同步更新 `sendRedirect` / form login 的断言为绝对 URL。全仓 **148 个用例全绿**，无破坏性 API 变更。

---

## [0.0.4] - 2026-11-21

维护与示例增强：**Server 响应头 / 版本元数据**、**弃用 API 全量迁移**（编译零 deprecation 警告）、**Main.kt 示例服务器重写并支持 HTTP Range 多线程下载**。此前未单独提交/打标签的 0.0.3 里程碑内容随本版本一并发布（见下节）。自动化测试 **141 个**全绿（5 模块，0 失败 / 0 错误 / 0 跳过），**无破坏性 API 变更**。

### 新增功能

- **Server 响应头与版本元数据**：新增 `HeaderUtils`；`Responses.write` 与 `ResponseStream.start` 统一附加 `Server` 头（缺省 `netty-server/<version>`，可用 `serverName` 覆盖）。版本号来自构建期展开的资源 `META-INF/attributes/com.mingliqiye.web.netty.version`（`${version}` ← `gradle.properties`），`NettyWebServer.serverName` 复用同一命名。
- **示例服务器（Main.kt）重写**：canonicalize 安全路径解析（防目录穿越、目录 → index.html）、HTML 错误页、`isWritable` 背压 + `copiedBuffer` 避免 ByteBuf 复用竞态、shutdown hook 优雅停机、`server-config.json` 外部配置。
- **HTTP Range 多线程下载（示例）**：`Accept-Ranges: bytes`；单段 `bytes=start-end` / `start-` / `-N` 后缀范围 → **206** + `Content-Range`；越界 → **416** + `Content-Range: bytes */total`；多段范围回退 200 全文；HEAD 仅回头部；`RandomAccessFile.seek` 定位，支持多客户端并发分段下载。

### 变更

- **7 处弃用 API 全量迁移**（Netty 4.2 / Jakarta WebSocket 2.2）：
  - `HttpContentCompressor` 弃用构造 → `StandardCompressionOptions.gzip/deflate`；
  - `NioEventLoopGroup` → `MultiThreadIoEventLoopGroup` + `NioIoHandler.newFactory()`；
  - `JdkSslContext` 弃用构造 → 显式 `ApplicationProtocolConfig.DISABLED` + `IdentityCipherSuiteFilter`；
  - `PerMessageDeflateServerExtensionHandshaker()` → `(0)`（默认窗口上限）；
  - `SendResult(Throwable)` → `SendResult(Session, Throwable)`；
  - 测试 `SelfSignedCertificate` → `netty-pkitesting` `CertificateBuilder` / `X509Bundle`（自签证书须 `setIsCertificateAuthority(true)` 以满足 Netty 根 CA 校验）；
  - `WebSocketClientCompressionHandler.INSTANCE` → `WebSocketClientCompressionHandler(0)`。
- 新增测试依赖 `io.netty:netty-pkitesting:4.2.19.Final`。
- 全项目 clean 重编译（main + test）**零 Kotlin deprecation 警告**。

### 文档

- README 版本号与依赖坐标示例更新至 `0.0.4`。

---

## [0.0.3] - 2026-11-20

> 注：0.0.3 未单独提交/打标签，其内容随 [0.0.4] 一并发布。

补齐 0.0.2 README 列出的**全部 9 项「未实现」**，新增 **2 个可选模块**（Redis 会话存储、JSP 引擎）。自动化测试达 **141 个**（5 模块，0 失败 / 0 错误 / 0 跳过）。配置实体均为带默认值的新增字段，**无破坏性 API 变更**。

### 新增模块

- **`netty-server-session-redis`**（`com.mingliqiye.web.netty.session`）：基于 Lettuce 7.5.2.RELEASE 的 `RedisSessionStore`，跨实例共享会话；`SET ... EX maxInactive` 随会话不活动超时自动过期，Java 序列化 `StoredSession`，可经 URI 或 `RedisClient` 构造、自定义 key 前缀（缺省 `netty:session:`）。
- **`netty-server-jsp`**（`com.mingliqiye.web.netty.jsp`）：仅嵌入 Tomcat Jasper 11.0.27 编译/执行引擎（ECJ + EL），不引入 Tomcat 连接器/容器。`JasperJspEngine` 经 ServiceLoader 自动挂载，支持 `*.jsp`/`*.jspx` 映射与 `addJspFile` 预编译。

### 新增功能

**HTTP 服务器内核（netty-server）**
- **TLS/SSL**：`NettyServerConfig.sslContext` 非 null 即启用 HTTPS（管线最前端挂 `SslHandler`）；容器侧 `isSecure()`/`getScheme()`/`getRequestURL()` 随之变化。
- **HTTP/2**：`http2Enabled` 开启后，明文支持 **h2c 升级**与 **prior-knowledge**，TLS 支持 **ALPN** 协商（`Http2Support.alpnConfig()`）；`Http2MultiplexHandler` 多路复用，每流经 `Http2StreamFrameToHttpObjectCodec` 复用同一套 HTTP/1.1 Servlet 业务管线；未协商到 h2 自动回退 HTTP/1.1。
- **响应压缩**：`ConfigurableCompressor`（继承 Netty `HttpContentCompressor`）按 `Accept-Encoding` 协商 **gzip/deflate**，支持 Content-Type 白名单、`minResponseSize` 门槛、`excludedUserAgents` 排除、压缩级别配置。
- **Trailer fields 捕获**：`RequestBody` 收集 `LastHttpContent.trailingHeaders()`，`isFinished` 标记 body 结束。

**Servlet 容器（netty-server-servlet6）**
- **容器管理的安全**：`Realm`/`InMemoryRealm` 认证域 + `LoginConfig`；**BASIC**（`WWW-Authenticate` 挑战）与 **FORM**（`/j_security_check` + `j_username`/`j_password` + 原始请求暂存回跳）认证；程序式 `login`/`authenticate`/`logout`；`getUserPrincipal`/`isUserInRole`/`getRemoteUser`/`getAuthType`；`declareRoles`/`setServletSecurity`（按 HTTP 方法约束、PERMIT/DENY）/`setRunAsRole` 全部生效；登录成功 `changeSessionId()` 防会话固定。
- **静态资源**：`DefaultServlet`（`docRoot` 非 null 自动注册映射 `/`），支持欢迎文件、目录列表（`listings`）、MIME、`Accept-Ranges`/Last-Modified、`If-Modified-Since`→304、单段 `Range`→206/416、`..` 越界→400；`getResource`/`getResourceAsStream`/`getRealPath`/`getResourcePaths` 支持 docRoot 文件系统解析（类路径回退）。
- **会话 URL 重写**：`encodeURL`/`encodeRedirectURL` 按生效跟踪模式追加 `;jsessionid`；请求侧解析并剥离路径参数后路由；`SessionTrackingMode` 支持 **COOKIE + URL**（SSL 须单独使用，init 后锁定）。
- **会话存储 SPI**：`SessionStore`（load/save/remove/loadAll/close）+ 可序列化 `StoredSession`；内置 `MemorySessionStore`（默认）与 `DiskSessionStore`（停机落盘、启动恢复）；`SessionManager` 在创建/属性变更/换 ID/访问时持久化，命中缺失惰性恢复。
- **WebSocket permessage-deflate**：服务端经 `PerMessageDeflateServerExtensionHandshaker` 协商压缩扩展，`getInstalledExtensions()` 报告。
- **WebSocket 客户端**：`connectToServer` 四形态（注解实例/类、`Endpoint`/类 + `ClientEndpointConfig`）全部实现，支持 `ws`/`wss`（TLS）与 `@ClientEndpoint`。
- **JSP 挂载**：新增 `JspEngine` SPI，容器经 ServiceLoader 发现引擎并自动注册 `*.jsp`/`*.jspx`；`ServletContext.addJspFile` 委托引擎注册命名 JSP Servlet。
- **Trailer fields 暴露**：`getTrailerFields()`/`isTrailerFieldsReady()` 在 body 结束后返回真实 trailer 表。

**Spring Boot Starter（starter4）**
- 消费标准 **`server.ssl.*`**（keystore/truststore、SSL bundle、`key-alias`、`client-auth` WANT/NEED、enabled-protocols/ciphers），`server.http2.enabled` 时自动加 ALPN。
- 消费 **`server.compression.*`**（enabled/mime-types/min-response-size/excluded-user-agents）与 **`server.http2.enabled`**。
- 新增 **`server.netty.session-store-path`** 启用磁盘会话持久化；`@ConditionalOnMissingBean(SessionStore)` 默认存储 Bean，用户自定义（如 Redis）时让位。

### 行为改进（规范对齐）

- `encodeURL`/`encodeRedirectURL` 由原样返回改为按 URL 跟踪模式重写。
- `getResource`/`getRealPath`/`getResourcePaths` 由仅类路径/返回 null 改为 docRoot 文件系统优先。
- `getTrailerFields` 由返回空表改为返回真实 trailer。
- `isSecure`/`getScheme`/`getRequestURL` 由恒 false/http 改为随 TLS 变化。
- `addJspFile` 与 WebSocket `connectToServer` 由抛 `UnsupportedOperationException` 改为完整实现。

### 文档

- **README 全面重写**：5 模块结构与依赖图、各功能章节与配置表（NettyServerConfig/ServletServerConfig/`server.netty.*`）、141 测试明细表、快速开始（含 HTTPS/HTTP2/压缩/会话存储 YAML 示例）。
- 「未实现」清单改为真实的「**已知限制**」，并澄清原生 WebSocket 端点升级发生在 Filter 链之前与 Tomcat `WsFilter` 语义一致（非缺陷）。

### 已知限制

- **HTTP/2 server push** 未实现（h2c/prior-knowledge/ALPN/多路复用已支持）。
- **fat-jar 内 JSP 编译**不支持（ECJ 类路径仅取 file: URL，嵌套 jar 不在其上）；`getJspConfigDescriptor` 返回 null，未捆绑 JSTL。
- **WebSocket 客户端**握手不协商 permessage-deflate（服务端支持）。
- **会话集群**：Redis 可共享会话但各节点惰性恢复、无内存活跃会话主动复制/事件广播；磁盘存储仅停机 `close()` 时整体落盘。
- **容器安全**为轻量 `Realm` 模型（非完整 JAAS），复杂授权建议结合应用层。

---

## [0.0.2] - 2026-11-20

初始发布。

- **Netty 4.2 + Kotlin 协程 HTTP 服务器内核**：聚合/流式双管线、挂起式协程工作池（信号量 + 有界 Channel 双重限流、503/500 降级）、流式请求体 autoRead 背压、`abandon()` 排水复用连接、`Expect: 100-continue`、chunked 流式响应、传输层自动选择（io_uring > epoll > kqueue > NIO）、同步绑定与幂等优雅停机。
- **Jakarta Servlet 6.1 容器**：规范优先级路由、Servlet/Filter 动态注册、五种分发（REQUEST/FORWARD/INCLUDE/ERROR/ASYNC）、错误页体系、HttpSession（Cookie 跟踪、changeSessionId、监听器）、异步 Servlet、multipart（每 Servlet 限额）、全部 8 类监听器、Servlet 6.x 新 API（getHttpServletMapping/getRequestId/getServletConnection 等）。
- **Jakarta WebSocket 2.2 服务端容器**：原生 `@ServerEndpoint`（路径模板 + `@PathParam`）与 Spring `@EnableWebSocket` 两条升级路径、编解码器、分片重组、ping/pong、Close 状态机、空闲检查。
- **Spring Boot 4 / Framework 7 嵌入式服务器 Starter**：替代 Tomcat/Jetty/Undertow，标准 `server.*` 属性、ServletContextInitializer 全量应用、错误页注册、优雅停机、`server.netty.*` 旋钮。

[0.0.7]: https://github.com/minglipro/netty-web-servlet/releases/tag/0.0.7
[0.0.6]: https://github.com/minglipro/netty-web-servlet/releases/tag/0.0.6
[0.0.5]: https://github.com/minglipro/netty-web-servlet/releases/tag/0.0.5
[0.0.4]: https://github.com/minglipro/netty-web-servlet/releases/tag/0.0.4
[0.0.3]: https://github.com/minglipro/netty-web-servlet/compare/0.0.2...0.0.4
[0.0.2]: https://github.com/minglipro/netty-web-servlet/releases/tag/0.0.2