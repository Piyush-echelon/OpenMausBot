package com.openmausbot.tablet

import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal HTTP/1.1 JSON bridge bound strictly to 127.0.0.1 and guarded by a
 * per-launch random Bearer token passed only to our embedded Node 24 server
 * (`OMB_ANDROID_CUA_URL` / `OMB_ANDROID_CUA_TOKEN`).
 */
class AndroidCuaBridgeServer(
    val port: Int = DEFAULT_PORT,
    private val bearerToken: String,
) {
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val socket = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        pool.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 10_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val headerBytes = readUntilHeadersEnd(input) ?: return
            val headerLines = headerBytes.toString(StandardCharsets.UTF_8).split("\r\n")
            if (headerLines.isEmpty()) return

            val parts = headerLines[0].split(" ")
            if (parts.size < 2) {
                writeJson(output, 400, JSONObject().put("error", "bad_request"))
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            val headers = mutableMapOf<String, String>()
            for (line in headerLines.drop(1)) {
                val sep = line.indexOf(':')
                if (sep > 0) {
                    headers[line.substring(0, sep).trim().lowercase()] = line.substring(sep + 1).trim()
                }
            }

            if (!authorized(headers["authorization"])) {
                writeJson(output, 401, JSONObject().put("error", "unauthorized"))
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1_048_576) ?: 0
            val bodyBytes = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(bodyBytes, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            val body = if (contentLength > 0) {
                runCatching { JSONObject(String(bodyBytes, 0, read, StandardCharsets.UTF_8)) }.getOrDefault(JSONObject())
            } else {
                JSONObject()
            }

            dispatch(output, method, path, body)
        }
    }

    private fun dispatch(output: OutputStream, method: String, path: String, body: JSONObject) {
        val service = MausAccessibilityService.instance
        if (method == "GET" && path == "/status") {
            writeJson(
                output,
                200,
                JSONObject()
                    .put("enabled", service != null)
                    .put("sdkInt", Build.VERSION.SDK_INT)
                    .put("screenshotSupported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R),
            )
            return
        }

        if (service == null) {
            writeJson(
                output,
                503,
                JSONObject().put("error", "accessibility_service_disabled"),
            )
            return
        }

        when {
            method == "GET" && path == "/tree" -> writeJson(output, 200, service.dumpTree())
            method == "GET" && path == "/screenshot" -> {
                val png = service.captureScreenshotPng()
                if (png == null) {
                    writeJson(output, 501, JSONObject().put("error", "screenshot_unavailable"))
                } else {
                    writeBytes(output, 200, "image/png", png)
                }
            }
            method == "POST" && path == "/tap" -> {
                val ok = service.tap(body.optDouble("x", 0.0).toFloat(), body.optDouble("y", 0.0).toFloat())
                writeJson(output, if (ok) 200 else 500, JSONObject().put("ok", ok))
            }
            method == "POST" && path == "/long-press" -> {
                val duration = body.optLong("durationMs", 650L)
                val ok = service.tap(body.optDouble("x", 0.0).toFloat(), body.optDouble("y", 0.0).toFloat(), duration)
                writeJson(output, if (ok) 200 else 500, JSONObject().put("ok", ok))
            }
            method == "POST" && path == "/swipe" -> {
                val ok = service.swipe(
                    body.optDouble("x1", 0.0).toFloat(),
                    body.optDouble("y1", 0.0).toFloat(),
                    body.optDouble("x2", 0.0).toFloat(),
                    body.optDouble("y2", 0.0).toFloat(),
                    body.optLong("durationMs", 300L),
                )
                writeJson(output, if (ok) 200 else 500, JSONObject().put("ok", ok))
            }
            method == "POST" && path == "/type" -> {
                val ok = service.typeText(body.optString("text", ""))
                writeJson(output, if (ok) 200 else 500, JSONObject().put("ok", ok))
            }
            method == "POST" && path == "/global" -> {
                val ok = service.performGlobal(body.optString("action", ""))
                writeJson(output, if (ok) 200 else 400, JSONObject().put("ok", ok))
            }
            method == "POST" && path == "/launch" -> {
                val ok = service.launchApp(body.optString("packageName", ""))
                writeJson(output, if (ok) 200 else 404, JSONObject().put("ok", ok))
            }
            else -> writeJson(output, 404, JSONObject().put("error", "not_found"))
        }
    }

    private fun authorized(header: String?): Boolean {
        if (header == null || !header.startsWith("Bearer ")) return false
        val provided = header.removePrefix("Bearer ").trim().toByteArray(StandardCharsets.UTF_8)
        val expected = bearerToken.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(provided, expected)
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArrayOutputStream? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val marker = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (out.size() < 16_384) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            matched = if (b.toByte() == marker[matched]) matched + 1 else if (b.toByte() == marker[0]) 1 else 0
            if (matched == marker.size) return out
        }
        return null
    }

    private fun writeJson(output: OutputStream, status: Int, json: JSONObject) {
        writeBytes(output, status, "application/json; charset=utf-8", json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeBytes(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            501 -> "Not Implemented"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        output.write(body)
        output.flush()
    }

    companion object {
        const val DEFAULT_PORT = 8798
    }
}
