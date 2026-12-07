package com.mingliqiye.web.netty.servlet.multipart

import jakarta.servlet.http.Part
import org.apache.commons.fileupload2.core.FileItem
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * 解析 [Part.write] 的目标路径：相对路径基于 multipart 存储目录 [location]。
 *
 * 拒绝绝对路径、根相对路径与包含 `..` 的路径，避免写到上传目录之外。
 */
internal fun resolvePartWritePath(fileName: String, location: Path): Path {
	require(fileName.isNotBlank()) { "Part.write() requires a non-empty file name" }
	val relative = Path.of(fileName)
	require(!relative.isAbsolute) { "Part.write() requires a relative path: $fileName" }
	require(relative.none { it.toString() == ".." }) { "Part.write() rejects path traversal: $fileName" }
	val base = location.toAbsolutePath().normalize()
	val target = base.resolve(relative).normalize()
	require(target.startsWith(base)) { "Part.write() escapes multipart location: $fileName" }
	return target
}

/**
 * 把 commons-fileupload2 的 [FileItem] 适配为 Servlet [Part]（文件 part；表单字段请见 [FormFieldPart]）。
 *
 * @property location 请求所属 MultipartConfig 的存储目录，[write] 的相对路径以此为基准。
 */
internal class FileItemPart(
	private val item: FileItem<*>,
	private val location: Path,
) : Part {
	override fun getInputStream(): InputStream = item.inputStream

	override fun getContentType(): String? = item.contentType

	override fun getName(): String = item.fieldName

	override fun getSubmittedFileName(): String? = item.name

	override fun getSize(): Long = item.size

	override fun write(fileName: String) {
		val target = resolvePartWritePath(fileName, location)
		target.parent?.let { Files.createDirectories(it) }
		item.write(target)
	}

	override fun delete() {
		item.delete()
	}

	override fun getHeader(name: String): String? = item.headers.getHeader(name)

	override fun getHeaders(name: String): Collection<String> = item.headers.getHeaders(name).asSequence().toList()

	override fun getHeaderNames(): Collection<String> = item.headers.headerNames.asSequence().toList()
}
