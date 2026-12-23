package com.cocoon.dptcreator.importer

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

data class ServerEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean
)

sealed interface ServerFetchOutcome {
    class Found(val bytes: ByteArray, val remotePath: String) : ServerFetchOutcome
    data class Browse(val currentPath: String, val entries: List<ServerEntry>) : ServerFetchOutcome
}

object ScummVmServerClient {
    const val DEFAULT_ADDRESS = "http://192.168.1.100:12345"
    private const val DEFAULT_PORT = 12345
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 10000

    /**
     * Normalizes user-entered server addresses (e.g. `192.168.1.100`, `192.168.1.100:12345`,
     * or `http://192.168.1.100:12345/filesAJAX`) to a clean `scheme://host:port` base URL.
     */
    fun normalizeBaseUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "Enter the ScummVM server address." }
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) trimmed else "http://$trimmed"

        val parsed = URI(withScheme)
        val scheme = parsed.scheme?.lowercase() ?: "http"
        val host = parsed.host?.takeIf { it.isNotBlank() }
            ?: error("Invalid server address: $rawInput")
        val port = if (parsed.port > 0) parsed.port else DEFAULT_PORT
        return "$scheme://$host:$port"
    }

    /**
     * Looks for `scummvm.ini` in `/root/` first for one-tap import; if absent, returns the
     * directory listing so the user can browse to it inside the dialog.
     */
    fun fetchScummVmIniAuto(rawAddress: String): ServerFetchOutcome {
        val baseUrl = normalizeBaseUrl(rawAddress)
        val rootResult = runCatching { listDirectory(baseUrl, "/root/") }
        if (rootResult.isSuccess) {
            val entries = rootResult.getOrThrow()
            val iniEntry = entries.firstOrNull {
                !it.isDirectory && it.name.equals("scummvm.ini", ignoreCase = true)
            }
            if (iniEntry != null) {
                return ServerFetchOutcome.Found(
                    bytes = downloadFile(baseUrl, iniEntry.path),
                    remotePath = iniEntry.path
                )
            }
            return ServerFetchOutcome.Browse("/root/", entries)
        }

        val topResult = runCatching { listDirectory(baseUrl, "/") }
        if (topResult.isSuccess) {
            val entries = topResult.getOrThrow()
            val iniEntry = entries.firstOrNull {
                !it.isDirectory && it.name.equals("scummvm.ini", ignoreCase = true)
            }
            if (iniEntry != null) {
                return ServerFetchOutcome.Found(
                    bytes = downloadFile(baseUrl, iniEntry.path),
                    remotePath = iniEntry.path
                )
            }
            return ServerFetchOutcome.Browse("/", entries)
        }

        // Fallback if `/list` is unavailable (e.g., server running without wwwroot.zip).
        val fallbackPath = "/root/scummvm.ini"
        val directBytes = runCatching { downloadFile(baseUrl, fallbackPath) }.getOrNull()
        if (directBytes != null && directBytes.isNotEmpty()) {
            return ServerFetchOutcome.Found(directBytes, fallbackPath)
        }

        throw rootResult.exceptionOrNull()
            ?: topResult.exceptionOrNull()
            ?: IllegalStateException("Could not reach ScummVM server at $baseUrl.")
    }

    fun listDirectory(baseUrl: String, path: String): List<ServerEntry> {
        val encodedPath = URLEncoder.encode(path, Charsets.UTF_8.name())
        val body = httpGetBytes("$baseUrl/list?path=$encodedPath").toString(Charsets.UTF_8)
        val json = JSONObject(body)
        if (!json.optString("type").equals("success", ignoreCase = true)) {
            error("ScummVM server could not list '$path'.")
        }
        val items = json.optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.getJSONObject(i)
                val icon = obj.optString("icon")
                val name = obj.optString("name").trim()
                val itemPath = obj.optString("path").trim()
                if (icon == "up.png" || name.equals("Parent directory", ignoreCase = true)) continue
                if (name.isNotEmpty() && itemPath.isNotEmpty()) {
                    add(
                        ServerEntry(
                            name = name.trimEnd('/'),
                            path = itemPath,
                            isDirectory = obj.optBoolean("isDirectory", false)
                        )
                    )
                }
            }
        }.sortedWith(compareBy<ServerEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun downloadFile(baseUrl: String, remotePath: String): ByteArray {
        val encodedPath = URLEncoder.encode(remotePath, Charsets.UTF_8.name())
        val bytes = httpGetBytes("$baseUrl/download?path=$encodedPath")
        require(bytes.isNotEmpty()) { "Downloaded file '$remotePath' is empty." }
        return bytes
    }

    fun parentPath(path: String): String {
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty()) return "/"
        val idx = trimmed.lastIndexOf('/')
        return if (idx <= 0) "/" else trimmed.substring(0, idx + 1)
    }

    private fun httpGetBytes(urlString: String): ByteArray {
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                error("Server returned HTTP $code for $urlString")
            }
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }
}
