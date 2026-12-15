package com.example.tailscaleautoexit

import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class TailscaleWebServer(
    val bindIp: String,
    private val requestedPort: Int,
    private val backend: PanelBackend,
    private val allowLoopbackForTests: Boolean = false
) {

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    val listeningPort: Int
        get() = serverSocket?.localPort ?: requestedPort

    val isRunning: Boolean
        get() = running && serverSocket?.isClosed == false

    @Synchronized
    fun start() {
        if (isRunning) return

        val allowedBind = TailscaleNetworkUtils.isTailscaleIpv4String(bindIp) ||
            (allowLoopbackForTests && bindIp == "127.0.0.1")
        if (!allowedBind) {
            throw IllegalArgumentException(
                "Refusing to bind web panel to non-Tailscale IP: $bindIp"
            )
        }

        val bindAddress = InetAddress.getByName(bindIp)
        val socket = ServerSocket(requestedPort, 16, bindAddress)
        serverSocket = socket
        running = true

        val threadCounter = AtomicInteger(1)
        val pool = Executors.newFixedThreadPool(8) { runnable ->
            Thread(runnable, "TailscaleWebWorker-${threadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        workerPool = pool

        val thread = Thread({
            while (running && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    pool.execute { handleClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (!running || socket.isClosed) break
                }
            }
        }, "TailscaleWebServer-Accept").apply {
            isDaemon = true
            start()
        }
        acceptThread = thread
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
                val output = BufferedOutputStream(sock.getOutputStream())

                val remoteAddr = sock.inetAddress
                if (remoteAddr == null ||
                    !TailscaleNetworkUtils.isAllowedPeerAddress(remoteAddr, allowLoopbackForTests)
                ) {
                    sendJson(
                        output,
                        403,
                        errorJson("Forbidden: only Tailscale peers may access this panel")
                    )
                    return
                }

                val requestLine = readHeaderLine(input, MAX_HEADER_LINE_BYTES) ?: return
                if (requestLine.isEmpty()) return

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    sendJson(output, 400, errorJson("Malformed HTTP request line"))
                    return
                }

                val method = parts[0].uppercase(Locale.ROOT)
                val target = parts[1]
                val qIndex = target.indexOf('?')
                val rawPath = if (qIndex >= 0) target.substring(0, qIndex) else target
                val rawQuery = if (qIndex >= 0) target.substring(qIndex + 1) else ""
                val queryParams = parseQueryParams(rawQuery)

                val headers = LinkedHashMap<String, String>()
                var totalHeaderBytes = requestLine.length
                var headerCount = 0
                while (true) {
                    val line = readHeaderLine(input, MAX_HEADER_LINE_BYTES) ?: break
                    if (line.isEmpty()) break
                    headerCount++
                    totalHeaderBytes += line.length
                    if (headerCount > MAX_HEADERS || totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                        sendJson(output, 431, errorJson("Request headers too large"))
                        return
                    }
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val value = line.substring(colon + 1).trim()
                        headers[name] = value
                    }
                }

                if (rawPath.startsWith("/api/") && !isAuthorized(headers)) {
                    sendJson(
                        output,
                        401,
                        JSONObject()
                            .put("ok", false)
                            .put("error", "PIN required")
                            .put("authRequired", true)
                    )
                    return
                }

                val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
                if (transferEncoding != null && transferEncoding.contains("chunked")) {
                    sendJson(
                        output,
                        411,
                        errorJson("Chunked transfer encoding is not supported; send Content-Length")
                    )
                    return
                }

                when (rawPath) {
                    "/", "/index.html" -> {
                        if (method != "GET" && method != "HEAD") {
                            sendJson(output, 405, errorJson("Method not allowed"))
                        } else {
                            sendText(
                                output = output,
                                statusCode = 200,
                                contentType = "text/html; charset=utf-8",
                                body = if (method == "HEAD") "" else backend.getPanelHtml()
                            )
                        }
                    }

                    "/favicon.ico" -> {
                        sendEmpty(output, 204)
                    }

                    "/api/status" -> {
                        if (method != "GET") {
                            sendJson(output, 405, errorJson("Expected GET"))
                        } else {
                            sendJson(output, 200, backend.getStatusJson())
                        }
                    }

                    "/api/file-drop" -> {
                        if (method != "POST") {
                            sendJson(output, 405, errorJson("Expected POST"))
                            return
                        }
                        val contentLengthHeader = headers["content-length"]
                        if (contentLengthHeader == null) {
                            sendJson(output, 411, errorJson("Content-Length header is required"))
                            return
                        }
                        val contentLength = contentLengthHeader.toLongOrNull()
                        if (contentLength == null || contentLength <= 0L) {
                            sendJson(output, 400, errorJson("Content-Length must be positive"))
                            return
                        }
                        if (contentLength > DeviceActions.MAX_FILE_DROP_BYTES) {
                            sendJson(output, 413, errorJson("File exceeds 200 MB limit"))
                            return
                        }

                        val filename = queryParams["name"]
                            ?.takeIf { it.isNotBlank() }
                            ?: extractFilenameFromDisposition(headers["content-disposition"])
                            ?: headers["x-filename"]
                        val contentType = headers["content-type"]

                        val boundedStream = BoundedInputStream(input, contentLength)
                        val (status, json) = backend.handleFileDrop(
                            filename = filename,
                            contentType = contentType,
                            stream = boundedStream,
                            contentLength = contentLength
                        )
                        boundedStream.drainRemaining()
                        sendJson(output, status, json)
                    }

                    "/api/exit-node",
                    "/api/charge-alert",
                    "/api/ring",
                    "/api/clipboard",
                    "/api/notify",
                    "/api/volume",
                    "/api/media",
                    "/api/ringer",
                    "/api/termux-ssh" -> {
                        if (method != "POST") {
                            sendJson(output, 405, errorJson("Expected POST"))
                            return
                        }
                        val bodyResult = readJsonBody(input, headers["content-length"])
                        if (bodyResult.errorStatus != null) {
                            sendJson(
                                output,
                                bodyResult.errorStatus,
                                errorJson(bodyResult.errorMessage ?: "Invalid request body")
                            )
                            return
                        }
                        val body = bodyResult.json ?: JSONObject()
                        val (status, response) = when (rawPath) {
                            "/api/exit-node" -> backend.handleExitNode(body)
                            "/api/charge-alert" -> backend.handleChargeAlert(body)
                            "/api/ring" -> backend.handleRing(body)
                            "/api/clipboard" -> backend.handleClipboard(body)
                            "/api/notify" -> backend.handleNotify(body)
                            "/api/volume" -> backend.handleVolume(body)
                            "/api/media" -> backend.handleMedia(body)
                            "/api/ringer" -> backend.handleRinger(body)
                            "/api/termux-ssh" -> backend.handleTermuxSsh(body)
                            else -> 404 to errorJson("Not found")
                        }
                        sendJson(output, status, response)
                    }

                    else -> {
                        sendJson(output, 404, errorJson("Unknown endpoint: $rawPath"))
                    }
                }
            } catch (_: HeaderTooLargeException) {
                try {
                    sendJson(socket.getOutputStream(), 431, errorJson("Request header too large"))
                } catch (_: IOException) {
                }
            } catch (e: Exception) {
                try {
                    sendJson(
                        socket.getOutputStream(),
                        500,
                        errorJson("Internal error: ${e.message ?: e.javaClass.simpleName}")
                    )
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val expected = backend.getPin().trim()
        if (expected.isEmpty()) return true

        val provided = headers["x-panel-pin"]
            ?: headers["authorization"]?.let { auth ->
                if (auth.startsWith("Bearer ", ignoreCase = true)) {
                    auth.substring(7).trim()
                } else {
                    null
                }
            }
            ?: return false

        if (provided.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            provided.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private data class JsonBodyResult(
        val json: JSONObject? = null,
        val errorStatus: Int? = null,
        val errorMessage: String? = null
    )

    private fun readJsonBody(input: BufferedInputStream, contentLengthHeader: String?): JsonBodyResult {
        if (contentLengthHeader == null) {
            return JsonBodyResult(errorStatus = 411, errorMessage = "Content-Length header is required")
        }
        val contentLength = contentLengthHeader.toIntOrNull()
        if (contentLength == null || contentLength < 0) {
            return JsonBodyResult(errorStatus = 400, errorMessage = "Invalid Content-Length")
        }
        if (contentLength > MAX_JSON_BODY_BYTES) {
            return JsonBodyResult(errorStatus = 413, errorMessage = "JSON payload exceeds 256 KB")
        }
        if (contentLength == 0) {
            return JsonBodyResult(json = JSONObject())
        }

        val buffer = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(buffer, offset, contentLength - offset)
            if (read == -1) {
                return JsonBodyResult(errorStatus = 400, errorMessage = "Unexpected EOF in request body")
            }
            offset += read
        }

        val text = String(buffer, StandardCharsets.UTF_8).trim()
        if (text.isEmpty()) {
            return JsonBodyResult(json = JSONObject())
        }
        return try {
            JsonBodyResult(json = JSONObject(text))
        } catch (_: JSONException) {
            JsonBodyResult(errorStatus = 400, errorMessage = "Malformed JSON payload")
        }
    }

    private class HeaderTooLargeException : IOException()

    private fun readHeaderLine(input: BufferedInputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream(128)
        var sawAnyByte = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sawAnyByte) out.toString(StandardCharsets.ISO_8859_1.name()) else null
            }
            sawAnyByte = true
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                if (out.size() >= maxBytes) {
                    throw HeaderTooLargeException()
                }
                out.write(b)
            }
        }
        return out.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            try {
                val decodedKey = URLDecoder.decode(key, StandardCharsets.UTF_8.name())
                val decodedVal = URLDecoder.decode(value, StandardCharsets.UTF_8.name())
                result[decodedKey] = decodedVal
            } catch (_: IllegalArgumentException) {
            }
        }
        return result
    }

    private fun extractFilenameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        for (segment in disposition.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.startsWith("filename=", ignoreCase = true)) {
                return trimmed.substring(9).trim().trim('"')
            }
        }
        return null
    }

    private fun sendJson(output: OutputStream, statusCode: Int, json: JSONObject) {
        sendText(output, statusCode, "application/json; charset=utf-8", json.toString())
    }

    private fun sendText(
        output: OutputStream,
        statusCode: Int,
        contentType: String,
        body: String
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase(statusCode)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        if (bytes.isNotEmpty()) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun sendEmpty(output: OutputStream, statusCode: Int) {
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reasonPhrase(statusCode)).append("\r\n")
            append("Content-Length: 0\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun errorJson(message: String): JSONObject {
        return JSONObject().put("ok", false).put("error", message)
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        504 -> "Gateway Timeout"
        else -> "Status $code"
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        limit: Long
    ) : InputStream() {
        private var remaining = limit

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        fun drainRemaining() {
            if (remaining <= 0L) return
            val sink = ByteArray(4096)
            while (remaining > 0L) {
                val n = read(sink, 0, minOf(sink.size.toLong(), remaining).toInt())
                if (n <= 0) break
            }
        }
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_TOTAL_HEADER_BYTES = 16 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_JSON_BODY_BYTES = 256 * 1024
    }
}
