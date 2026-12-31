package com.openmausbot.tablet

import android.os.Build
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Mints and persists an owner+client session cookie inside WebView's CookieManager
 * via the embedded server's loopback pairing endpoints.
 *
 * The bundled server intentionally rejects unauthenticated browser/WebView requests
 * (requests carrying Sec-Fetch-* headers) with 401. Native Kotlin HttpURLConnection
 * sends no Sec-Fetch-* headers, so on loopback it can open a one-time pairing code
 * and trade it for an HttpOnly session cookie — the same model used by `openmausbot pair`.
 */
object LocalBrowserSession {
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val MAX_ATTEMPTS = 2

    fun hasSessionCookie(baseUrl: String): Boolean {
        val cookie = CookieManager.getInstance().getCookie(baseUrl) ?: return false
        return cookie.split(';').any { it.trim().startsWith("omb_session_") }
    }

    fun ensurePaired(baseUrl: String, log: (String) -> Unit = {}) {
        val normalized = baseUrl.trimEnd('/')
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)

        val existing = cookies.getCookie(normalized)
        if (!existing.isNullOrBlank() && isSessionCookieValid(normalized, existing)) {
            return
        }

        val label = deviceLabel()
        var lastError: Exception? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val pairingBody = JSONObject()
                    .put("label", label)
                    .put("scopes", JSONArray(listOf("admin", "client")))
                val pairing = postJson("$normalized/api/auth/pairing", pairingBody)
                val code = pairing.json.optString("code").trim()
                if (code.isEmpty()) {
                    throw IllegalStateException("Pairing response missing code")
                }

                val pairBody = JSONObject()
                    .put("code", code)
                    .put("cookie", true)
                    .put("label", label)
                val paired = postJson("$normalized/api/auth/pair", pairBody)
                val sessionCookies = paired.setCookies.filter { it.trimStart().startsWith("omb_session_") }
                if (sessionCookies.isEmpty()) {
                    throw IllegalStateException("Pair response missing omb_session_ Set-Cookie header")
                }

                for (header in sessionCookies) {
                    cookies.setCookie(normalized, header)
                }
                cookies.flush()

                val stored = cookies.getCookie(normalized)
                if (stored.isNullOrBlank() || !isSessionCookieValid(normalized, stored)) {
                    throw IllegalStateException("Stored WebView session cookie failed validation")
                }

                log("Signed in embedded WebView session ($label)")
                return
            } catch (error: Exception) {
                lastError = error
                if (attempt < MAX_ATTEMPTS) {
                    Thread.sleep(300L)
                }
            }
        }
        throw IllegalStateException(
            "Failed to pair embedded WebView session: ${lastError?.message ?: "unknown error"}",
            lastError,
        )
    }

    private fun isSessionCookieValid(baseUrl: String, cookieHeader: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("$baseUrl/api/auth/session").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Cookie", cookieHeader)
                // Ask the server to validate the cookie as a browser request instead of bare loopback.
                setRequestProperty("Sec-Fetch-Site", "same-origin")
                setRequestProperty("Sec-Fetch-Dest", "empty")
            }
            if (connection.responseCode != 200) return false
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            JSONObject(body).optString("kind") == "session"
        } catch (_: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }

    private data class JsonResponse(
        val json: JSONObject,
        val setCookies: List<String>,
    )

    private fun postJson(url: String, payload: JSONObject): JsonResponse {
        var connection: HttpURLConnection? = null
        try {
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setFixedLengthStreamingMode(bytes.size)
            }
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw IllegalStateException("POST $url returned HTTP $status: $text")
            }
            val setCookies = connection.headerFields.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value.orEmpty() }
            val json = if (text.isBlank()) JSONObject() else JSONObject(text)
            return JsonResponse(json, setCookies)
        } finally {
            connection?.disconnect()
        }
    }

    private fun deviceLabel(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isEmpty()) "OpenMausBot Tablet" else "OpenMausBot Tablet ($model)"
    }
}
