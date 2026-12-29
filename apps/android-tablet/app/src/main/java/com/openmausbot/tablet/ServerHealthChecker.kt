package com.openmausbot.tablet

import java.net.HttpURLConnection
import java.net.URL

data class HealthResult(
    val ok: Boolean,
    val detail: String,
)

object ServerHealthChecker {
    fun check(baseUrl: String): HealthResult {
        val endpoint = "${baseUrl.trimEnd('/')}/api/health"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 3500
                instanceFollowRedirects = true
            }
            val code = connection.responseCode
            if (code in 200..399) {
                HealthResult(true, "HTTP $code")
            } else {
                HealthResult(false, "HTTP $code")
            }
        } catch (error: Exception) {
            HealthResult(false, error.message ?: error.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }
}
