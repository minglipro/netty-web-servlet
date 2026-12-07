package com.mingliqiye.web.netty.servlet.multipart

import jakarta.servlet.http.Part
import org.apache.commons.fileupload2.core.FileItem
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 把 commons-fileupload2 的**表单字段**（普通文本字段）适配为 Servlet [Part]。
 *
 * Servlet 规范要求 [jakarta.servlet.ServletRequest.getParts] 返回 multipart 请求中的**全部** part，
 * 表单字段（没有 filename 的 part）也在内，其 [Part.getSubmittedFileName] 必须为 `null`。
 * Spring MVC 的 `@RequestPart` 正是依赖这一点：它先 `request.getPart(name)`，
 * 再按 submittedFileName 是否为空来区分文件与普通字段。
 *
 * 之前的实现把表单字段只并入请求参数、不放进 `getParts()`，导致 `@RequestPart("text")` 一律
 * 抛 `MissingServletRequestPartException`。
 *
 * @property location 请求所属 MultipartConfig 的存储目录，[write] 的相对路径以此为基准。
 */
internal class FormFieldPart(
	private val item: FileItem<*>,
	private val location: Path,
) : Part {
	override fun getInputStream(): InputStream = item.inputStream

	override fun getContentType(): String? = item.contentType

	override fun getName(): String = item.fieldName

	/** 表单字段没有文件名，按规范返回 null。 */
	override fun getSubmittedFileName(): String? = null

	override fun getSize(): Long = item.size

	override fun write(fileName: String) {
		val target = resolvePartWritePath(fileName, location)
		target.parent?.let { Files.createDirectories(it) }
		item.inputStream.use { input ->
			Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
		}
	}

	override fun delete() {
		item.delete()
	}

	override fun getHeader(name: String): String? = item.headers.getHeader(name)

	override fun getHeaders(name: String): Collection<String> = item.headers.getHeaders(name).asSequence().toList()

	override fun getHeaderNames(): Collection<String> = item.headers.headerNames.asSequence().toList()
}
