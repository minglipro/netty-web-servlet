package com.mingliqiye.web.netty.servlet.http

import com.mingliqiye.web.netty.server.io.RequestBody
import com.mingliqiye.web.netty.servlet.async.AsyncContextImpl
import com.mingliqiye.web.netty.servlet.core.ServletContainer
import com.mingliqiye.web.netty.servlet.multipart.FileItemPart
import com.mingliqiye.web.netty.servlet.multipart.FormFieldPart
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.QueryStringDecoder
import io.netty.handler.codec.http.cookie.ServerCookieDecoder
import jakarta.servlet.AsyncContext
import jakarta.servlet.DispatcherType
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.ServletConnection
import jakarta.servlet.ServletContext
import jakarta.servlet.ServletException
import jakarta.servlet.ServletInputStream
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.SessionTrackingMode
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletMapping
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpSession
import jakarta.servlet.http.MappingMatch
import jakarta.servlet.http.Part
import org.apache.commons.fileupload2.core.DiskFileItemFactory
import org.apache.commons.fileupload2.jakarta.servlet6.JakartaServletFileUpload
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.Charset
import java.security.Principal
import java.util.Collections
import java.util.Enumeration
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * HttpServletRequest 实现：包装 Netty 请求头与流式 [RequestBody]。
 *
 * 容器特定语义：
 * - 参数惰性解析（query + form-urlencoded + multipart 表单字段），编码取 setCharacterEncoding > 容器默认 > UTF-8；
 * - multipart 只解析一次，getParameter/getParts 的调用顺序不影响结果；
 * - multipart 限额优先取每 Servlet 的 MultipartConfig，缺省回退容器全局配置；
 * - ERROR/FORWARD/ASYNC 分发期间 [_dispatchUri] 重写 requestURI/queryString；
 * - 会话支持 Cookie 与 URL（;jsessionid 路径参数）双跟踪，Cookie 属性遵循 SessionCookieConfig；
 * - 路由基于未解码的原始路径（rawPath），getRequestURI 返回原始编码形态且不含 jsessionid。
 */
internal class HttpServletRequestImpl(
	val nettyRequest: HttpRequest,
	val body: RequestBody,
	val ctx: ChannelHandlerContext,
	val container: ServletContainer,
	val servletResponse: HttpServletResponseImpl,
) : HttpServletRequest {
	companion object {
		private val log = com.mingliqiye.logger.Loggers.getLogger<HttpServletRequestImpl>()
		private val JSESSIONID_PATTERN = Regex(";jsessionid=([^;/?#]+)", RegexOption.IGNORE_CASE)

		private fun stripPathParameters(path: String): String {
			if (';' !in path) return path
			return path.split('/').joinToString("/") { it.substringBefore(';') }
		}

		/** HTTP-date 的 RFC 850 格式（两位年份）。 */
		private val RFC_850_DATE_TIME = java.time.format.DateTimeFormatter.ofPattern(
			"dd-MMM-yy HH:mm:ss zzz", Locale.US
		)

		/**
		 * HTTP-date 的 RFC 1123 格式（已去掉星期，避免星期与日期不一致时解析失败）。
		 * 日期用 `d` 而非 `dd`：RFC 1123 允许单位数日（`Tue, 3 Jun 2008 ...`）。
		 */
		private val RFC_1123_DATE_TIME = java.time.format.DateTimeFormatter.ofPattern(
			"d MMM yyyy HH:mm:ss zzz", Locale.US
		)

		/** HTTP-date 的 asctime 格式（无时区，按 GMT 解释）。 */
		private val ASCTIME_DATE_TIME = java.time.format.DateTimeFormatter.ofPattern(
			"MMM d HH:mm:ss yyyy", Locale.US
		).withZone(java.time.ZoneOffset.UTC)

		/** 去掉开头的星期（RFC 1123/850 的 `Sun, ` 与 asctime 的 `Sun ` 两种写法）。 */
		private val WEEKDAY_PREFIX = Regex("^[A-Za-z]+(?:,\\s*|\\s+)")

		/** 解析 HTTP-date（RFC 1123 / RFC 850 / asctime），全部失败返回 null。 */
		private fun parseHttpDate(value: String): Long? {
			// asctime 的日期可能用空格补齐（Sun Nov  6 ...），先归一化空白再去掉星期。
			val normalized = value.trim().replace(Regex("\\s+"), " ").replaceFirst(WEEKDAY_PREFIX, "")
			try {
				return java.time.ZonedDateTime.parse(normalized, RFC_1123_DATE_TIME)
					.toInstant().toEpochMilli()
			} catch (_: Exception) {
				// 尝试下一种格式
			}
			try {
				val parsed = java.time.ZonedDateTime.parse(normalized, RFC_850_DATE_TIME)
				// RFC 850 的两位年份：超过当前年份 50 年的按上个世纪解释（RFC 7231 7.1.1.1）。
				val year = if (parsed.year > java.time.LocalDate.now().year + 50) parsed.year - 100 else parsed.year
				return parsed.withYear(year).toInstant().toEpochMilli()
			} catch (_: Exception) {
				// 尝试下一种格式
			}
			try {
				return java.time.ZonedDateTime.parse(normalized, ASCTIME_DATE_TIME)
					.toInstant().toEpochMilli()
			} catch (_: Exception) {
				return null
			}
		}

		/** 路径百分号解码：不把 `+` 当空格（与 query 解码区分），非法转义保留原值。 */
		private fun decodePath(value: String): String {
			if ('%' !in value) return value
			val out = StringBuilder(value.length)
			var i = 0
			while (i < value.length) {
				if (value[i] != '%') {
					out.append(value[i])
					i++
					continue
				}
				val bytes = java.io.ByteArrayOutputStream()
				while (i < value.length && value[i] == '%') {
					if (i + 2 >= value.length) return value
					val hi = Character.digit(value[i + 1], 16)
					val lo = Character.digit(value[i + 2], 16)
					if (hi < 0 || lo < 0) return value
					bytes.write((hi shl 4) or lo)
					i += 3
				}
				out.append(String(bytes.toByteArray(), Charsets.UTF_8))
			}
			return out.toString()
		}

		/**
		 * 解析 Host 头：`host:port`、`[v6]:port`、无端口三种形态。
		 * IPv6 字面量保留方括号（与 requestURL 拼接一致），无端口时端口为 null。
		 */
		private fun parseHostHeader(value: String): Pair<String, Int?> {
			if (value.startsWith("[")) {
				val end = value.indexOf(']')
				if (end > 0) {
					val host = value.substring(0, end + 1)
					val port = value.substring(end + 1).removePrefix(":").toIntOrNull()
					return host to port
				}
			}
			val colon = value.indexOf(':')
			return if (colon >= 0) {
				value.substring(0, colon) to value.substring(colon + 1).toIntOrNull()
			} else {
				value to null
			}
		}
	}

	private val attributes = ConcurrentHashMap<String, Any>()
	private val decoder = QueryStringDecoder(nettyRequest.uri())

	/** 剥离路径参数后的原始（未解码）路由路径（;jsessionid 等不参与 Servlet 匹配）。 */
	private val cleanPath: String = stripPathParameters(decoder.rawPath())

	/** URL 路径参数中携带的会话 ID（;jsessionid=...）。 */
	private val urlSessionId: String? = JSESSIONID_PATTERN.find(decoder.rawPath())?.groupValues?.get(1)

	private val cookieSessionId: String? by lazy {
		cookies?.firstOrNull { it.name == servletContext.sessionCookieConfig.name }?.value
	}

	/** 参数、parts 与输入流缓存共用一把锁，保证并发下只解析一次、不会重复读已耗尽的 body。 */
	private val cacheLock = Any()

	@Volatile
	private var charset: Charset? = null

	@Volatile
	private var parameters: MutableMap<String, MutableList<String>>? = null

	@Volatile
	private var parts: List<Part>? = null

	/** multipart 表单字段（解析 parts 时记录），由 [cacheLock] 保护。 */
	private var multipartFields: List<Pair<String, String>>? = null
	private var multipartFieldsMerged = false

	@Volatile
	private var servletInputStream: ServletInputStream? = null

	@Volatile
	private var servletReader: BufferedReader? = null

	@Volatile
	private var inputStreamUsed = false

	@Volatile
	private var readerUsed = false

	private var session: HttpSession? = null
	private var asyncContext: AsyncContextImpl? = null

	internal var _servletPath: String = ""
	internal var _pathInfo: String? = null
	internal var _dispatcherType: DispatcherType = DispatcherType.REQUEST
	internal var _servletName: String = ""
	internal var _mappingPattern: String? = null
	internal var _matchPath: String = ""
	internal var _multipartConfig: jakarta.servlet.MultipartConfigElement? = null
	internal var _asyncSupported: Boolean = true

	/** startAsync 是否曾经成功过；置位后永不回退（供分发/清理逻辑判断）。 */
	@Volatile
	internal var _asyncEverStarted: Boolean = false

	/** 分发期间的 URI 重写（ERROR/FORWARD/ASYNC），null 表示原始请求 URI。 */
	internal var _dispatchUri: String? = null

	/** 请求已升级为 WebSocket：容器不再写出 HTTP 响应，连接由 WS 会话接管。 */
	internal var _upgraded = false

	/** run-as 身份：目标 Servlet 声明 runAsRole 时，执行期间覆盖认证主体。 */
	internal var _runAs: com.mingliqiye.web.netty.servlet.security.RealmPrincipal? = null

	private val _requestId: String = UUID.randomUUID().toString()

	override fun getMethod(): String = nettyRequest.method().name()

	override fun getRequestURI(): String = _dispatchUri?.substringBefore('?') ?: cleanPath

	override fun getRequestURL(): StringBuffer {
		val host = getHeader("Host") ?: "${getLocalName()}:${getLocalPort()}"
		return StringBuffer("$scheme://$host$requestURI")
	}

	override fun getQueryString(): String? =
		(_dispatchUri ?: nettyRequest.uri()).substringAfter('?', "").ifEmpty { null }

	override fun getContextPath(): String = container.config.contextPath

	override fun getServletPath(): String = decodePath(_servletPath)

	override fun getPathInfo(): String? = _pathInfo?.let { decodePath(it) }

	override fun getPathTranslated(): String? = null

	override fun getProtocol(): String = nettyRequest.protocolVersion().text()

	override fun getScheme(): String = if (isSecure) "https" else "http"

	override fun getServerName(): String =
		getHeader("Host")?.let { parseHostHeader(it).first } ?: getLocalName()

	override fun getServerPort(): Int =
		getHeader("Host")?.let { parseHostHeader(it).second } ?: getLocalPort()

	override fun getRemoteAddr(): String =
		(ctx.channel().remoteAddress() as? InetSocketAddress)?.address?.hostAddress ?: ""

	override fun getRemoteHost(): String =
		(ctx.channel().remoteAddress() as? InetSocketAddress)?.hostString ?: getRemoteAddr()

	override fun getRemotePort(): Int =
		(ctx.channel().remoteAddress() as? InetSocketAddress)?.port ?: 0

	override fun getLocalName(): String =
		(ctx.channel().localAddress() as? InetSocketAddress)?.address?.hostAddress ?: ""

	override fun getLocalAddr(): String = getLocalName()

	override fun getLocalPort(): Int =
		(ctx.channel().localAddress() as? InetSocketAddress)?.port ?: 0

	/** 连接是否经 TLS（本通道或父通道管线中存在 SslHandler；HTTP/2 流子通道的 SslHandler 在父通道）。 */
	private val secure: Boolean = run {
		var channel: io.netty.channel.Channel? = ctx.channel()
		var found = false
		while (channel != null) {
			if (channel.pipeline().get(io.netty.handler.ssl.SslHandler::class.java) != null) {
				found = true
				break
			}
			channel = channel.parent()
		}
		found
	}

	override fun isSecure(): Boolean = secure

	override fun getHeader(name: String): String? = nettyRequest.headers().get(name)

	override fun getHeaders(name: String): Enumeration<String> =
		Collections.enumeration(nettyRequest.headers().getAll(name))

	override fun getHeaderNames(): Enumeration<String> =
		Collections.enumeration(nettyRequest.headers().names().toList())

	override fun getIntHeader(name: String): Int = getHeader(name)?.toIntOrNull() ?: -1

	override fun getDateHeader(name: String): Long {
		val value = getHeader(name) ?: return -1
		return parseHttpDate(value)
			?: throw IllegalArgumentException("Cannot parse date header $name: $value")
	}

	override fun getCookies(): Array<Cookie>? {
		val header = getHeader("Cookie") ?: return null
		val decoded = ServerCookieDecoder.STRICT.decode(header)
		if (decoded.isEmpty()) return null
		return decoded.map { Cookie(it.name(), it.value()) }.toTypedArray()
	}

	override fun getContentType(): String? = nettyRequest.headers().get("Content-Type")

	override fun getContentLength(): Int = getContentLengthLong().toInt()

	override fun getContentLengthLong(): Long =
		nettyRequest.headers().get("Content-Length")?.toLongOrNull() ?: -1L

	override fun getCharacterEncoding(): String? = charset?.name()

	override fun setCharacterEncoding(encoding: String) {
		// 规范要求参数解析后调用无效果（不抛异常）。
		synchronized(cacheLock) {
			if (parameters != null) return
			charset = Charset.forName(encoding)
		}
	}

	private fun effectiveCharset(): Charset =
		charset ?: container.defaultRequestEncoding?.let { Charset.forName(it) } ?: Charsets.UTF_8

	override fun getInputStream(): ServletInputStream = synchronized(cacheLock) {
		check(!readerUsed) { "getReader() has already been called on this request" }
		inputStreamUsed = true
		servletInputStream ?: NettyServletInputStream(body).also { servletInputStream = it }
	}

	override fun getReader(): BufferedReader = synchronized(cacheLock) {
		check(!inputStreamUsed) { "getInputStream() has already been called on this request" }
		readerUsed = true
		servletReader ?: BufferedReader(InputStreamReader(body.inputStream, effectiveCharset()))
			.also { servletReader = it }
	}

	private fun parseParameters(): MutableMap<String, MutableList<String>> {
		parameters?.let { return it }
		synchronized(cacheLock) {
			parameters?.let { return it }
			val result = LinkedHashMap<String, MutableList<String>>()
			// 分发期间以 _dispatchUri（含 query）为基准，保证 FORWARD/ERROR/ASYNC 目标参数生效。
			QueryStringDecoder(_dispatchUri ?: nettyRequest.uri(), effectiveCharset()).parameters()
				.forEach { (k, v) -> result.getOrPut(k) { mutableListOf() }.addAll(v) }
			val type = contentType
			when {
				type != null && type.startsWith("multipart/", true) -> {
					// multipart 表单字段也是请求参数；parts 只解析一次，不会重复读 body。
					parseMultipart()
					mergeMultipartFieldsLocked(result)
				}

				type != null && type.startsWith("application/x-www-form-urlencoded", true) -> {
					val formBody = body.inputStream.readBytes().toString(effectiveCharset())
					QueryStringDecoder("?$formBody", effectiveCharset()).parameters()
						.forEach { (k, v) -> result.getOrPut(k) { mutableListOf() }.addAll(v) }
				}
			}
			parameters = result
			return result
		}
	}

	/** 把 multipart 表单字段并入参数表（只并入一次）。 */
	private fun mergeMultipartFieldsLocked(target: MutableMap<String, MutableList<String>>) {
		if (multipartFieldsMerged) return
		multipartFields?.forEach { (name, value) ->
			target.getOrPut(name) { mutableListOf() }.add(value)
		}
		multipartFieldsMerged = true
	}

	/**
	 * 解析 multipart（只解析一次，结果同时供 getParts 与 getParameter 使用）。
	 * 表单字段既并入请求参数，也保留为 Part；文件与字段 part 都记录上传目录供 [Part.write] 使用。
	 */
	private fun parseMultipart(): List<Part> {
		parts?.let { return it }
		synchronized(cacheLock) {
			parts?.let { return it }
			val mc = _multipartConfig
			log.debug { "Parsing multipart for $requestURI (perServletConfig=${mc != null})" }
			// write() 相对路径的基准目录：当前 Servlet 的 MultipartConfig.location，缺省回退临时目录。
			val location = mc?.location?.takeIf { it.isNotEmpty() }?.let { java.nio.file.Path.of(it) }
				?: java.nio.file.Path.of(System.getProperty("java.io.tmpdir"))
			val factory = DiskFileItemFactory.builder()
			if (mc?.location?.isNotEmpty() == true) factory.setPath(location)
			val upload = JakartaServletFileUpload(factory.get())
			upload.fileSizeMax = mc?.maxFileSize?.let { if (it < 0) Long.MAX_VALUE else it }
				?: container.config.multipartMaxFileSize
			upload.sizeMax = mc?.maxRequestSize?.let { if (it < 0) Long.MAX_VALUE else it }
				?: container.config.multipartMaxRequestSize
			val items = upload.parseRequest(this)
			val result = mutableListOf<Part>()
			val fields = mutableListOf<Pair<String, String>>()
			for (item in items) {
				if (item.isFormField) {
					// 表单字段既并入请求参数（getParameter 可用），也保留为 Part（getPart 可用）。
					// Servlet 规范要求 getParts() 返回全部 part，Spring 的 @RequestPart 依赖这一点。
					fields.add(item.fieldName to item.getString(effectiveCharset()))
					result.add(FormFieldPart(item, location))
				} else {
					result.add(FileItemPart(item, location))
				}
			}
			parts = result
			multipartFields = fields
			log.debug { "Multipart parsed: ${result.size} part(s) for $requestURI" }
			return result
		}
	}

	override fun getParameter(name: String): String? = parseParameters()[name]?.firstOrNull()

	override fun getParameterNames(): Enumeration<String> =
		Collections.enumeration(parseParameters().keys)

	override fun getParameterValues(name: String): Array<String>? =
		parseParameters()[name]?.toTypedArray()

	override fun getParameterMap(): Map<String, Array<String>> =
		parseParameters().mapValues { it.value.toTypedArray() }

	override fun getParts(): Collection<Part> {
		val type = contentType
		if (type == null || !type.startsWith("multipart/", true)) {
			throw ServletException("Request is not multipart")
		}
		return parseMultipart()
	}

	override fun getPart(name: String): Part? {
		val type = contentType
		if (type == null || !type.startsWith("multipart/", true)) return null
		return getParts().firstOrNull { it.name == name }
	}

	/** 删除本次请求解析出的 multipart 临时文件；未解析过则不做事，重复调用安全。 */
	internal fun cleanupMultipart() {
		val parsed = parts ?: return
		for (part in parsed) {
			try {
				part.delete()
			} catch (e: Exception) {
				log.debug { "Failed to delete multipart item: ${e.message}" }
			}
		}
	}

	override fun getAttribute(name: String): Any? = attributes[name]

	override fun getAttributeNames(): Enumeration<String> = Collections.enumeration(attributes.keys)

	override fun setAttribute(name: String, value: Any?) {
		if (value == null) {
			removeAttribute(name)
			return
		}
		val old = attributes.put(name, value)
		if (old == null) {
			container.bus.requestAttributeAdded(this, name, value)
		} else {
			container.bus.requestAttributeReplaced(this, name, old)
		}
	}

	override fun removeAttribute(name: String) {
		val old = attributes.remove(name) ?: return
		container.bus.requestAttributeRemoved(this, name, old)
	}

	override fun getLocale(): Locale = locales.nextElement()

	override fun getLocales(): Enumeration<Locale> {
		val header = getHeader("Accept-Language")
			?: return Collections.enumeration(listOf(Locale.getDefault()))
		val locales = header.split(",").mapNotNull {
			val tag = it.trim().substringBefore(';')
			runCatching { Locale.forLanguageTag(tag) }.getOrNull()
		}.ifEmpty { listOf(Locale.getDefault()) }
		return Collections.enumeration(locales)
	}

	override fun getRequestedSessionId(): String? {
		val modes = servletContext.effectiveSessionTrackingModes
		if (SessionTrackingMode.COOKIE in modes && cookieSessionId != null) return cookieSessionId
		if (SessionTrackingMode.URL in modes) return urlSessionId
		return null
	}

	override fun getSession(create: Boolean): HttpSession? {
		session?.let {
			if ((it as com.mingliqiye.web.netty.servlet.session.HttpSessionImpl).valid) return it
		}
		val manager = container.sessions
		var found = manager.find(requestedSessionId)
		val cookieEnabled = SessionTrackingMode.COOKIE in servletContext.effectiveSessionTrackingModes
		if (found == null && create) {
			found = manager.create()
			if (cookieEnabled) {
				servletResponse.addCookie(sessionCookie(found.id))
			}
		} else if (found != null && cookieEnabled && isRequestedSessionIdFromURL) {
			servletResponse.addCookie(sessionCookie(found.id))
		}
		session = found
		return found
	}

	override fun getSession(): HttpSession? = getSession(true)

	override fun changeSessionId(): String {
		val current = session as? com.mingliqiye.web.netty.servlet.session.HttpSessionImpl
			?: throw IllegalStateException("No session associated with request")
		val renewed = container.sessions.changeId(current)
		session = renewed
		if (SessionTrackingMode.COOKIE in servletContext.effectiveSessionTrackingModes) {
			servletResponse.addCookie(sessionCookie(renewed.id))
		}
		return renewed.id
	}

	private fun sessionCookie(id: String): Cookie {
		val cfg = servletContext.sessionCookieConfig
		val cookie = Cookie(cfg.name, id)
		cookie.path = cfg.path ?: contextPath.ifEmpty { "/" }
		cfg.domain?.let { cookie.domain = it }
		cookie.isHttpOnly = cfg.isHttpOnly
		cookie.secure = cfg.isSecure
		if (cfg.maxAge >= 0) cookie.maxAge = cfg.maxAge
		return cookie
	}

	override fun isRequestedSessionIdValid(): Boolean =
		container.sessions.find(requestedSessionId) != null

	override fun isRequestedSessionIdFromCookie(): Boolean =
		SessionTrackingMode.COOKIE in servletContext.effectiveSessionTrackingModes && cookieSessionId != null

	override fun isRequestedSessionIdFromURL(): Boolean =
		!isRequestedSessionIdFromCookie &&
			SessionTrackingMode.URL in servletContext.effectiveSessionTrackingModes &&
			urlSessionId != null

	override fun getAuthType(): String? {
		val session = getSession(false) ?: return null
		return session.getAttribute(com.mingliqiye.web.netty.servlet.core.ServletContainer.AUTH_TYPE_KEY) as? String
	}

	override fun getRemoteUser(): String? = effectivePrincipal()?.name

	private fun effectivePrincipal(): com.mingliqiye.web.netty.servlet.security.RealmPrincipal? =
		_runAs ?: container.principalOf(this)

	override fun isUserInRole(role: String): Boolean = effectivePrincipal()?.roles?.contains(role) ?: false

	override fun getUserPrincipal(): Principal? = effectivePrincipal()

	override fun authenticate(response: HttpServletResponse): Boolean {
		if (effectivePrincipal() != null) return true
		return container.challenge(this, response as HttpServletResponseImpl)
	}

	override fun login(username: String, password: String) {
		val realm = container.config.realm
			?: throw ServletException("No realm configured")
		val principal = realm.authenticate(username, password)
			?: throw ServletException("Login failed for user '$username'")
		val authType = container.config.loginConfig?.authMethod?.name
			?: com.mingliqiye.web.netty.servlet.security.AuthMethod.BASIC.name
		container.establishLogin(this, principal, authType)
	}

	override fun logout() {
		val session = getSession(false) ?: return
		session.removeAttribute(com.mingliqiye.web.netty.servlet.core.ServletContainer.PRINCIPAL_KEY)
		session.removeAttribute(com.mingliqiye.web.netty.servlet.core.ServletContainer.AUTH_TYPE_KEY)
		session.invalidate()
	}

	override fun <T : jakarta.servlet.http.HttpUpgradeHandler> upgrade(handlerClass: Class<T>): T =
		throw UnsupportedOperationException("Upgrade not supported")

	override fun getRequestDispatcher(path: String): RequestDispatcher? =
		container.getRequestDispatcher(path)

	override fun getServletContext(): ServletContext = container.context

	override fun startAsync(): AsyncContext = startAsync(this, servletResponse)

	override fun startAsync(request: ServletRequest, response: ServletResponse): AsyncContext {
		check(isAsyncSupported) { "Async not supported for this request" }
		check(!isAsyncStarted) { "Async already started" }
		val async = AsyncContextImpl(this, servletResponse, container, request, response)
		asyncContext = async
		_asyncEverStarted = true
		container.scheduleAsyncTimeout(async)
		log.debug { "Async started for $requestURI (timeout=${async.timeout}ms)" }
		return async
	}

	override fun isAsyncStarted(): Boolean = asyncContext != null && !asyncContext!!.completed

	override fun isAsyncSupported(): Boolean = _asyncSupported

	override fun getAsyncContext(): AsyncContext =
		asyncContext ?: throw IllegalStateException("Async not started")

	internal fun asyncCompleted() {
		asyncContext = null
	}

	internal fun resetAsyncForDispatch() {
		asyncContext = null
		_dispatcherType = DispatcherType.ASYNC
	}

	override fun getDispatcherType(): DispatcherType = _dispatcherType

	override fun getHttpServletMapping(): HttpServletMapping {
		val pattern = _mappingPattern
		val match = when {
			pattern == null -> MappingMatch.DEFAULT
			pattern.isEmpty() -> MappingMatch.CONTEXT_ROOT
			pattern == "/" -> MappingMatch.DEFAULT
			pattern.startsWith("*.") -> MappingMatch.EXTENSION
			pattern.endsWith("/*") -> MappingMatch.PATH
			else -> MappingMatch.EXACT
		}
		val matchValue = when (match) {
			MappingMatch.EXTENSION -> pattern!!.substring(2)
			MappingMatch.PATH -> getPathInfo()?.removePrefix("/") ?: ""
			MappingMatch.EXACT -> decodePath(_matchPath)
			else -> ""
		}
		return object : HttpServletMapping {
			override fun getMatchValue(): String = matchValue
			override fun getPattern(): String = pattern ?: ""
			override fun getServletName(): String = _servletName
			override fun getMappingMatch(): MappingMatch = match
		}
	}

	override fun getRequestId(): String = _requestId

	override fun getProtocolRequestId(): String = ""

	override fun getServletConnection(): ServletConnection = object : ServletConnection {
		override fun getConnectionId(): String = _requestId
		override fun getProtocolConnectionId(): String = ""
		override fun getProtocol(): String = this@HttpServletRequestImpl.protocol
		override fun isSecure(): Boolean = secure
	}

	override fun getTrailerFields(): Map<String, String> =
		if (body.isFinished) body.trailerFields else emptyMap()

	override fun isTrailerFieldsReady(): Boolean = body.isFinished
}
