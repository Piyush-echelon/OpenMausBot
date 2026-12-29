package com.openmausbot.tablet

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class SavedServer(
    val name: String,
    val url: String,
    val lastConnectedMs: Long,
)

object ServerConfig {
    const val TERMUX_LOCAL_URL = "http://127.0.0.1:8799"
    const val TERMUX_SETUP_COMMAND =
        "pkg update -y && pkg install -y nodejs-lts git && npm install -g openmausbot && openmausbot serve --host 127.0.0.1 --port 8799"

    private const val PREFS_NAME = "omb_tablet_prefs"
    private const val KEY_SERVERS = "saved_servers"
    private const val KEY_LAST_URL = "last_server_url"
    private const val KEY_KEEP_AWAKE = "keep_screen_awake"
    private const val KEY_TEXT_ZOOM = "web_text_zoom"

    fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.contains("://")) {
            trimmed
        } else {
            val isLocal = trimmed.startsWith("localhost") ||
                trimmed.startsWith("127.0.0.1") ||
                trimmed.startsWith("10.") ||
                trimmed.startsWith("192.168.") ||
                Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(trimmed)
            if (isLocal) "http://$trimmed" else "https://$trimmed"
        }
        val uri = Uri.parse(withScheme)
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return withScheme.trimEnd('/')
    }

    fun isLocalHost(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase() ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1"
    }

    fun isPlainHttpRemote(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.scheme.equals("http", ignoreCase = true) && !isLocalHost(url)
    }

    fun defaultLabelForUrl(url: String): String {
        if (url == TERMUX_LOCAL_URL) return "This tablet (Termux)"
        val host = Uri.parse(url).host
        return if (!host.isNullOrBlank()) host else url
    }

    fun loadServers(context: Context): List<SavedServer> {
        val raw = prefs(context).getString(KEY_SERVERS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val url = obj.optString("url")
                    if (url.isNotBlank()) {
                        add(
                            SavedServer(
                                name = obj.optString("name", defaultLabelForUrl(url)),
                                url = url,
                                lastConnectedMs = obj.optLong("lastConnectedMs", 0L),
                            ),
                        )
                    }
                }
            }.sortedByDescending { it.lastConnectedMs }
        }.getOrDefault(emptyList())
    }

    fun saveServer(context: Context, name: String, url: String) {
        val existing = loadServers(context).filterNot { it.url == url }
        val entry = SavedServer(
            name = name.ifBlank { defaultLabelForUrl(url) },
            url = url,
            lastConnectedMs = System.currentTimeMillis(),
        )
        val merged = listOf(entry) + existing
        writeServers(context, merged)
        setLastUrl(context, url)
    }

    fun removeServer(context: Context, url: String) {
        val filtered = loadServers(context).filterNot { it.url == url }
        writeServers(context, filtered)
        if (getLastUrl(context) == url) {
            setLastUrl(context, null)
        }
    }

    fun getLastUrl(context: Context): String? = prefs(context).getString(KEY_LAST_URL, null)

    fun setLastUrl(context: Context, url: String?) {
        prefs(context).edit().apply {
            if (url == null) remove(KEY_LAST_URL) else putString(KEY_LAST_URL, url)
        }.apply()
    }

    fun isKeepScreenAwake(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_AWAKE, false)

    fun setKeepScreenAwake(context: Context, awake: Boolean) {
        prefs(context).edit().putBoolean(KEY_KEEP_AWAKE, awake).apply()
    }

    fun getTextZoom(context: Context): Int = prefs(context).getInt(KEY_TEXT_ZOOM, 100).coerceIn(75, 150)

    fun setTextZoom(context: Context, zoom: Int) {
        prefs(context).edit().putInt(KEY_TEXT_ZOOM, zoom.coerceIn(75, 150)).apply()
    }

    private fun writeServers(context: Context, servers: List<SavedServer>) {
        val array = JSONArray()
        for (server in servers) {
            array.put(
                JSONObject()
                    .put("name", server.name)
                    .put("url", server.url)
                    .put("lastConnectedMs", server.lastConnectedMs),
            )
        }
        prefs(context).edit().putString(KEY_SERVERS, array.toString()).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
