package com.example.tailscaleautoexit

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class TailscaleWebServerTest {

    private var server: TailscaleWebServer? = null

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private class FakePanelBackend(var configuredPin: String = "") : PanelBackend {
        var uploadedFilename: String? = null
        var uploadedContentType: String? = null
        var uploadedBytes: ByteArray = ByteArray(0)
        var lastClipboardText: String? = null
        var lastExitNodeBody: JSONObject? = null

        override fun getPin(): String = configuredPin

        override fun getPanelHtml(): String = "<html><body><h1>Test Panel</h1></body></html>"

        override fun getStatusJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("tailscaleIp", "100.64.1.2")

        override fun handleExitNode(body: JSONObject): Pair<Int, JSONObject> {
            lastExitNodeBody = body
            return 200 to JSONObject().put("ok", true).put("message", "Exit node updated")
        }

        override fun handleChargeAlert(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)

        override fun handleRing(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)

        override fun handleClipboard(body: JSONObject): Pair<Int, JSONObject> {
            lastClipboardText = body.optString("text", "")
            return 200 to JSONObject().put("ok", true)
        }

        override fun handleFileDrop(
            filename: String?,
            contentType: String?,
            stream: InputStream,
            contentLength: Long
        ): Pair<Int, JSONObject> {
            uploadedFilename = filename
            uploadedContentType = contentType
            uploadedBytes = stream.readBytes()
            return 200 to JSONObject()
                .put("ok", true)
                .put("bytes", uploadedBytes.size)
        }

        override fun handleNotify(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)

        override fun handleVolume(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)

        override fun handleMedia(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)

        override fun handleRinger(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)

        override fun handleTermuxSsh(body: JSONObject): Pair<Int, JSONObject> =
            200 to JSONObject().put("ok", true)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesToBindToWildcardAddress() {
        TailscaleWebServer("0.0.0.0", 0, FakePanelBackend()).start()
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesToBindToLanAddress() {
        TailscaleWebServer("192.168.1.100", 0, FakePanelBackend()).start()
    }

    @Test
    fun pinProtectionHtmlStatusControlAndBinaryFileDropWorkEndToEnd() {
        val backend = FakePanelBackend(configuredPin = "4242")
        val srv = TailscaleWebServer("127.0.0.1", 0, backend, allowLoopbackForTests = true)
        srv.start()
        server = srv

        val baseUrl = "http://127.0.0.1:${srv.listeningPort}"

        // 1. HTML shell is served with 200 even when PIN is configured
        val htmlConn = (URL("$baseUrl/").openConnection() as HttpURLConnection)
        assertEquals(200, htmlConn.responseCode)
        val htmlBody = htmlConn.inputStream.bufferedReader().readText()
        assertTrue(htmlBody.contains("Test Panel"))

        // 2. Unauthenticated API request returns 401
        val unauthConn = (URL("$baseUrl/api/status").openConnection() as HttpURLConnection)
        assertEquals(401, unauthConn.responseCode)
        val unauthJson = JSONObject(unauthConn.errorStream.bufferedReader().readText())
        assertFalse(unauthJson.getBoolean("ok"))
        assertTrue(unauthJson.getBoolean("authRequired"))

        // 3. Authenticated GET /api/status via X-Panel-Pin returns 200
        val authConn = (URL("$baseUrl/api/status").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Panel-Pin", "4242")
        }
        assertEquals(200, authConn.responseCode)
        val statusJson = JSONObject(authConn.inputStream.bufferedReader().readText())
        assertTrue(statusJson.getBoolean("ok"))
        assertEquals("100.64.1.2", statusJson.getString("tailscaleIp"))

        // 4. Authenticated JSON POST via Bearer token forwards body
        val postConn = (URL("$baseUrl/api/clipboard").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Authorization", "Bearer 4242")
            setRequestProperty("Content-Type", "application/json")
        }
        val payload = JSONObject().put("text", "hello tailnet").toString().toByteArray(StandardCharsets.UTF_8)
        postConn.setFixedLengthStreamingMode(payload.size)
        postConn.outputStream.use { it.write(payload) }
        assertEquals(200, postConn.responseCode)
        assertEquals("hello tailnet", backend.lastClipboardText)

        // 5. Binary-safe file drop streaming preserves exact arbitrary bytes including CR/LF/NUL/0xFF
        val binaryData = ByteArray(128 * 1024) { idx ->
            when (idx % 5) {
                0 -> 0x00
                1 -> 0xFF.toByte()
                2 -> '\r'.code.toByte()
                3 -> '\n'.code.toByte()
                else -> (idx and 0x7F).toByte()
            }
        }
        val uploadConn = (URL("$baseUrl/api/file-drop?name=test%20image%2B1.png").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("X-Panel-Pin", "4242")
            setRequestProperty("Content-Type", "image/png")
        }
        uploadConn.setFixedLengthStreamingMode(binaryData.size)
        uploadConn.outputStream.use { it.write(binaryData) }

        assertEquals(200, uploadConn.responseCode)
        val uploadResp = JSONObject(uploadConn.inputStream.bufferedReader().readText())
        assertEquals(binaryData.size, uploadResp.getInt("bytes"))
        assertEquals("test image+1.png", backend.uploadedFilename)
        assertEquals("image/png", backend.uploadedContentType)
        assertArrayEquals(binaryData, backend.uploadedBytes)
    }
}
