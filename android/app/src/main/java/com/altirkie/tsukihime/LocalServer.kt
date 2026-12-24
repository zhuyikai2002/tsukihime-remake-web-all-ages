package com.altirkie.tsukihime

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 与上游 launcher/server/local_server.py 协议一致的本机 HTTP 服务器。
 *
 * - 固定端口 18888：WebView 的 localStorage / IndexedDB origin 稳定，存档不因端口变化丢失。
 * - APK 内的 assets 通过 AssetFileDescriptor 直接按偏移读取，实现零解压、零拷贝的 HTTP Range。
 * - /api/local-save 把存档原子写入 filesDir/saves，配合浏览器侧三层防丢。
 */
class LocalServer(private val context: Context) {

	companion object {
		private const val TAG = "TsukiServer"
		const val BASE_PORT = 18888
		private const val PORT_TRIES = 24
		private const val MAX_SAVE_BYTES = 16 * 1024 * 1024
		private const val SAVE_NAME = "tsukihime_autosave.thfull"
		private const val CHUNK = 256 * 1024
		private const val HEAD_LIMIT = 64 * 1024

		private val RANGE_RE = Regex("^bytes=(\\d*)-(\\d*)$")
		private val IMMUTABLE_EXTS = setOf(
			".ogg", ".opus", ".m4a", ".webm", ".mp3", ".wav", ".flac",
			".webp", ".png", ".jpg", ".jpeg", ".avif", ".svg", ".woff2", ".wasm",
		)
		private val IMMUTABLE_PREFIXES = listOf(
			"assets/", "remake-assets/", "remake-voice/", "static/", "bilingual/", "icons/", "res/",
		)

		private val MIME = mapOf(
			".html" to "text/html; charset=utf-8",
			".js" to "application/javascript; charset=utf-8",
			".mjs" to "application/javascript; charset=utf-8",
			".css" to "text/css; charset=utf-8",
			".json" to "application/json; charset=utf-8",
			".txt" to "text/plain; charset=utf-8",
			".webp" to "image/webp",
			".png" to "image/png",
			".jpg" to "image/jpeg",
			".jpeg" to "image/jpeg",
			".avif" to "image/avif",
			".svg" to "image/svg+xml",
			".ico" to "image/x-icon",
			".woff2" to "font/woff2",
			".ogg" to "audio/ogg",
			".opus" to "audio/ogg",
			".webm" to "audio/webm",
			".mp3" to "audio/mpeg",
			".m4a" to "audio/mp4",
			".wav" to "audio/wav",
			".flac" to "audio/flac",
			".wasm" to "application/wasm",
		)
	}

	private data class Request(
		val method: String,
		val target: String,
		val version: String,
		val headers: Map<String, String>,
	)

	private val assets: AssetManager = context.assets
	private val apkPath: String = context.applicationInfo.sourceDir
	private val savesDir = File(context.filesDir, "saves")
	private val pool: ExecutorService = Executors.newCachedThreadPool()
	private val running = AtomicBoolean(false)
	private var serverSocket: ServerSocket? = null

	private val etagSuffix: String by lazy {
		val stamp = runCatching { File(apkPath).lastModified() }.getOrDefault(0L)
		stamp.toString(16)
	}

	@Volatile
	var port: Int = BASE_PORT
		private set

	/** 启动并返回实际监听端口。 */
	fun start(): Int {
		savesDir.mkdirs()
		var lastError: Exception? = null
		for (i in 0 until PORT_TRIES) {
			val candidate = BASE_PORT + i
			try {
				val s = ServerSocket(candidate, 64, InetAddress.getByName("127.0.0.1"))
				s.reuseAddress = true
				serverSocket = s
				port = candidate
				running.set(true)
				pool.execute { acceptLoop(s) }
				Log.i(TAG, "本地服务器已启动 http://127.0.0.1:$port/")
				return port
			} catch (e: Exception) {
				lastError = e
				Log.w(TAG, "端口 $candidate 不可用：${e.message}")
			}
		}
		throw IllegalStateException("无法启动本地服务器：${lastError?.message}")
	}

	fun stop() {
		running.set(false)
		runCatching { serverSocket?.close() }
		serverSocket = null
		pool.shutdownNow()
	}

	private fun acceptLoop(server: ServerSocket) {
		while (running.get()) {
			val socket = try {
				server.accept()
			} catch (e: Exception) {
				if (running.get()) Log.w(TAG, "accept 失败：${e.message}")
				break
			}
			pool.execute { handleConnection(socket) }
		}
	}

	// ---------------------------------------------------------------- HTTP 基础

	private fun readLine(input: InputStream): String? {
		val sb = StringBuilder(128)
		while (true) {
			val b = input.read()
			if (b == -1) return if (sb.isEmpty()) null else sb.toString()
			if (b == '\n'.code) {
				if (sb.isNotEmpty() && sb.last() == '\r') sb.deleteAt(sb.length - 1)
				return sb.toString()
			}
			sb.append(b.toChar())
			if (sb.length > 8192) throw IOException("请求头过长")
		}
	}

	private fun readHeaders(input: InputStream): Map<String, String> {
		val headers = HashMap<String, String>(16)
		var total = 0
		while (true) {
			val line = readLine(input) ?: break
			if (line.isEmpty()) break
			total += line.length
			if (total > HEAD_LIMIT) throw IOException("请求头过大")
			val idx = line.indexOf(':')
			if (idx <= 0) continue
			headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
		}
		return headers
	}

	private fun handleConnection(socket: Socket) {
		try {
			socket.soTimeout = 20_000
			socket.tcpNoDelay = true
			val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
			val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
			while (running.get()) {
				val line = readLine(input) ?: return
				if (line.isEmpty()) continue
				val parts = line.split(' ')
				if (parts.size < 3) return
				val request = Request(
					method = parts[0].uppercase(),
					target = parts[1],
					version = parts[2],
					headers = readHeaders(input),
				)
				val close = shouldClose(request)
				route(request, input, output, close)
				output.flush()
				if (close) return
			}
		} catch (_: IOException) {
			// 客户端主动断开（WebView 取消预载很常见），无需处理
		} catch (e: Exception) {
			Log.w(TAG, "连接处理异常：${e.message}")
		} finally {
			runCatching { socket.close() }
		}
	}

	private fun shouldClose(request: Request): Boolean {
		val conn = request.headers["connection"]?.lowercase()
		if (conn?.contains("close") == true) return true
		return request.version.equals("HTTP/1.0", ignoreCase = true)
	}

	private fun route(request: Request, input: InputStream, output: OutputStream, close: Boolean) {
		val pathname = runCatching {
			Uri.decode(request.target.substringBefore('?'))
		}.getOrElse { request.target.substringBefore('?') }

		if (pathname == "/api/ping") {
			sendJson(output, 200, """{"ok":1,"tsukiLocalServer":1}""", close, request.method == "HEAD")
			return
		}
		if (pathname == "/api/fonts") {
			handleFonts(request, output, close)
			return
		}
		if (pathname == "/api/local-save") {
			handleSave(request, input, output, close)
			return
		}
		if (pathname.startsWith("/fonts/")) {
			serveStatic(
				pathname, output, close,
				headOnly = request.method == "HEAD",
				range = null,
				ifNoneMatch = request.headers["if-none-match"],
			)
			return
		}

		when (request.method) {
			"GET", "HEAD" -> serveStatic(
				pathname, output, close,
				headOnly = request.method == "HEAD",
				range = request.headers["range"],
				ifNoneMatch = request.headers["if-none-match"],
			)
			else -> sendSimple(output, 405, "Method Not Allowed", close)
		}
	}

	// ---------------------------------------------------------------- 静态资源

	/** 归一化到 assets 内的相对路径；越界返回 null。 */
	private fun normalize(rawPath: String): String? {
		if (rawPath.indexOf('\u0000') >= 0) return null
		var rel = rawPath.replace('\\', '/').trimStart('/')
		val segments = ArrayDeque<String>()
		for (seg in rel.split('/')) {
			when (seg) {
				"", "." -> Unit
				".." -> if (segments.isNotEmpty()) segments.removeLast() else return null
				else -> segments.addLast(seg)
			}
		}
		rel = segments.joinToString("/")
		if (rel.isEmpty()) rel = "index.html"
		return rel
	}

	private fun assetFd(rel: String): AssetFileDescriptor? =
		try {
			assets.openFd(rel)
		} catch (_: Exception) {
			null
		}

	private fun assetLength(rel: String): Long? = assetFd(rel)?.use { it.declaredLength }

	private fun serveStatic(
		rawPath: String,
		output: OutputStream,
		close: Boolean,
		headOnly: Boolean,
		range: String?,
		ifNoneMatch: String?,
	) {
		var rel = normalize(rawPath)
		if (rel == null) {
			sendSimple(output, 403, "Forbidden", close)
			return
		}

		var fd = assetFd(rel)
		if (fd == null) {
			// 无扩展名的前端路由回退到 index.html
			if (!rel.substringAfterLast('/').contains('.')) {
				rel = "index.html"
				fd = assetFd(rel)
			}
		}
		val handle = fd
		if (handle == null) {
			// 可能被压缩的条目：退化为流式读取（无 Range）
			serveFromStream(rel, output, close, headOnly)
			return
		}

		handle.use { afd ->
			val size = afd.declaredLength.coerceAtLeast(0L)
			val ext = rel.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }.lowercase()
			val type = MIME[ext] ?: "application/octet-stream"
			val etag = "W/\"$size-$etagSuffix\""
			val immutable = rel != "index.html" && rel != "manifest.json" &&
				!rel.startsWith("remake-config/") && !rel.startsWith("fonts/") &&
				(ext in IMMUTABLE_EXTS || IMMUTABLE_PREFIXES.any { rel.startsWith(it) })
			val cacheControl =
				if (rel.startsWith("fonts/") && ext == ".woff2") "private, max-age=31536000, immutable"
				else if (immutable) "public, max-age=31536000, immutable"
				else "no-cache"

			var start = 0L
			var end = if (size > 0) size - 1 else 0L
			var status = 200
			var partial = false
			if (!range.isNullOrBlank() && size > 0) {
				val m = RANGE_RE.find(range.trim())
				if (m != null) {
					val (sStr, eStr) = m.destructured
					if (sStr.isEmpty() && eStr.isNotEmpty()) {
						start = maxOf(0L, size - eStr.toLong())
						end = size - 1
						partial = true
					} else if (sStr.isNotEmpty()) {
						start = sStr.toLong()
						end = if (eStr.isNotEmpty()) minOf(eStr.toLong(), size - 1) else size - 1
						if (start in 0..end && end < size) partial = true
						else {
							writeHead(output, 416, "Range Not Satisfiable", listOf("Content-Range" to "bytes */$size", "Content-Length" to "0"), close)
							return
						}
					}
				}
			}
			if (partial) status = 206
			val length = if (size == 0L) 0L else end - start + 1

			if (!partial && range.isNullOrBlank() && ifNoneMatch != null &&
				ifNoneMatch.split(',').any { it.trim() == etag }
			) {
				writeHead(
					output, 304, "Not Modified",
					listOf("ETag" to etag, "Cache-Control" to cacheControl), close,
				)
				return@use
			}

			val headers = mutableListOf(
				"Content-Type" to type,
				"Accept-Ranges" to "bytes",
				"ETag" to etag,
				"Cache-Control" to cacheControl,
				"Content-Length" to length.toString(),
			)
			if (partial) headers.add("Content-Range" to "bytes $start-$end/$size")
			writeHead(output, status, if (partial) "Partial Content" else "OK", headers, close)
			if (headOnly || length == 0L) return
			streamFd(afd, start, length, output, close)
		}
	}

	private fun serveFromStream(rel: String, output: OutputStream, close: Boolean, headOnly: Boolean) {
		val bytes: ByteArray? = try {
			assets.open(rel).use { it.readBytes() }
		} catch (_: Exception) {
			null
		}
		if (bytes == null) {
			sendSimple(output, 404, "Not Found", close)
			return
		}
		val ext = rel.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }.lowercase()
		writeHead(
			output, 200, "OK",
			listOf(
				"Content-Type" to (MIME[ext] ?: "application/octet-stream"),
				"Content-Length" to bytes.size.toString(),
				"Cache-Control" to "no-cache",
			),
			close,
		)
		if (!headOnly) output.write(bytes)
	}

	private fun streamFd(fd: AssetFileDescriptor, start: Long, count: Long, output: OutputStream, close: Boolean) {
		RandomAccessFile(apkPath, "r").use { raf ->
			raf.seek(fd.startOffset + start)
			val buf = ByteArray(CHUNK)
			var remaining = count
			while (remaining > 0) {
				val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
				if (n <= 0) break
				try {
					output.write(buf, 0, n)
				} catch (_: IOException) {
					return
				}
				remaining -= n
			}
		}
	}

	// ---------------------------------------------------------------- API

	private fun handleFonts(request: Request, output: OutputStream, close: Boolean) {
		val withVersions = request.target.contains("versions=1")
		val names = try {
			assets.list("fonts")?.filter { n ->
				!n.startsWith('.') && (n.endsWith(".woff2", true) || n.endsWith(".font.json", true))
			} ?: emptyList()
		} catch (_: Exception) {
			emptyList()
		}
		val payload = if (withVersions) {
			names.joinToString(",", "[", "]") { n ->
				val len = assetLength("fonts/$n") ?: 0L
				"""["$n","${len.toString(16)}"]"""
			}
		} else {
			names.joinToString(",", "[", "]") { "\"$it\"" }
		}
		sendJson(output, 200, payload, close, headOnly = request.method == "HEAD")
	}

	private fun handleSave(request: Request, input: InputStream, output: OutputStream, close: Boolean) {
		val primary = File(savesDir, SAVE_NAME)
		val backup = File(savesDir, "$SAVE_NAME.bak")
		when (request.method) {
			"OPTIONS" -> writeHead(
				output, 204, "No Content",
				listOf("Allow" to "GET, HEAD, POST, DELETE, OPTIONS", "X-Tsuki-Local-Save" to "1", "Content-Length" to "0"),
				true,
			)
			"GET", "HEAD" -> {
				val raw = readValidSave(primary) ?: readValidSave(backup)
				if (raw == null) {
					sendJson(output, 200, """{"tsukiLocalSave":1,"exists":false}""", close, request.method == "HEAD")
					return
				}
				val source = if (readValidSave(primary) != null) "primary" else "backup"
				val head = """{"tsukiLocalSave":1,"exists":true,"source":"$source","data":""".toByteArray(Charsets.UTF_8)
				writeHead(
					output, 200, "OK",
					listOf(
						"Content-Type" to "application/json; charset=utf-8",
						"Cache-Control" to "no-store, no-cache, must-revalidate",
						"X-Tsuki-Local-Save" to "1",
						"Content-Length" to (head.size + raw.size + 1).toString(),
					),
					close,
				)
				if (request.method != "HEAD") {
					output.write(head)
					output.write(raw)
					output.write('}'.code)
				}
			}
			"POST" -> {
				val declared = request.headers["content-length"]?.toLongOrNull() ?: -1L
				if (declared <= 0) {
					sendJson(output, 400, """{"tsukiLocalSave":1,"ok":false,"error":"missing_body"}""", close)
					return
				}
				if (declared > MAX_SAVE_BYTES) {
					sendJson(output, 413, """{"tsukiLocalSave":1,"ok":false,"error":"too_large"}""", close)
					return
				}
				val body = ByteArray(declared.toInt())
				var read = 0
				while (read < body.size) {
					val n = input.read(body, read, body.size - read)
					if (n <= 0) break
					read += n
				}
				if (read != body.size) {
					sendJson(output, 400, """{"tsukiLocalSave":1,"ok":false,"error":"truncated_body"}""", close)
					return
				}
				val valid = runCatching {
					val obj = JSONObject(String(body, Charsets.UTF_8))
					obj.has("settings")
				}.getOrDefault(false)
				if (!valid) {
					sendJson(output, 400, """{"tsukiLocalSave":1,"ok":false,"error":"invalid_json"}""", close)
					return
				}
				try {
					savesDir.mkdirs()
					val tmp = File(savesDir, "$SAVE_NAME.tmp")
					FileOutputStream(tmp).use { fos ->
						fos.write(body)
						fos.flush()
						runCatching { fos.fd.sync() }
					}
					if (primary.isFile && primary.length() > 0) {
						runCatching { primary.copyTo(File(savesDir, "$SAVE_NAME.bak.tmp"), overwrite = true) }
						runCatching { File(savesDir, "$SAVE_NAME.bak.tmp").renameTo(backup) }
					}
					if (!tmp.renameTo(primary)) {
						tmp.copyTo(primary, overwrite = true)
						tmp.delete()
					}
					sendJson(output, 200, """{"tsukiLocalSave":1,"ok":true,"bytes":${body.size}}""", close)
				} catch (e: Exception) {
					Log.e(TAG, "存档写入失败", e)
					sendJson(output, 500, """{"tsukiLocalSave":1,"ok":false,"error":"io_error"}""", close)
				}
			}
			"DELETE" -> {
				runCatching {
					if (primary.isFile) {
						primary.copyTo(File(savesDir, "$SAVE_NAME.erased.bak"), overwrite = true)
						primary.delete()
					}
					backup.delete()
				}
				sendJson(output, 200, """{"tsukiLocalSave":1,"ok":true,"cleared":true}""", close)
			}
			else -> writeHead(
				output, 405, "Method Not Allowed",
				listOf("Allow" to "GET, HEAD, POST, DELETE, OPTIONS", "Content-Length" to "0"),
				close,
			)
		}
	}

	private fun readValidSave(file: File): ByteArray? = try {
		if (!file.isFile) null
		else {
			val raw = file.readBytes()
			if (raw.isEmpty()) null
			else {
				val obj = JSONObject(String(raw, Charsets.UTF_8))
				if (obj.has("settings")) raw else null
			}
		}
	} catch (_: Exception) {
		null
	}

	// ---------------------------------------------------------------- 响应工具

	private fun writeHead(
		output: OutputStream,
		status: Int,
		reason: String,
		headers: List<Pair<String, String>>,
		close: Boolean,
	) {
		val sb = StringBuilder(256)
		sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
		for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
		if (close) sb.append("Connection: close\r\n") else sb.append("Connection: keep-alive\r\n")
		sb.append("\r\n")
		output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
	}

	private fun sendSimple(output: OutputStream, status: Int, message: String, close: Boolean) {
		val body = message.toByteArray(Charsets.UTF_8)
		writeHead(
			output, status, message,
			listOf("Content-Type" to "text/plain; charset=utf-8", "Content-Length" to body.size.toString()),
			close,
		)
		output.write(body)
	}

	private fun sendJson(output: OutputStream, status: Int, payload: String, close: Boolean, headOnly: Boolean = false) {
		val body = payload.toByteArray(Charsets.UTF_8)
		writeHead(
			output, status, "OK",
			listOf(
				"Content-Type" to "application/json; charset=utf-8",
				"Cache-Control" to "no-store, no-cache, must-revalidate",
				"X-Tsuki-Local-Save" to "1",
				"Content-Length" to body.size.toString(),
			),
			close,
		)
		if (!headOnly) output.write(body)
	}
}
