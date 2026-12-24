package com.cocoon.dptcreator.importer

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.cocoon.dptcreator.data.GameEntry
import org.json.JSONObject

object GameListImporter {
    fun isScummVmIni(resolver: ContentResolver, uri: Uri): Boolean {
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        return name?.endsWith(".ini", ignoreCase = true) == true
    }

    fun read(resolver: ContentResolver, uri: Uri): List<GameEntry> {
        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Could not read selected file.")
        return readBytes(bytes)
    }

    fun readBytes(bytes: ByteArray): List<GameEntry> {
        val text = decodeText(bytes)
        val normalized = text.removePrefix("\uFEFF").trimStart()
        return when {
            looksLikeIni(normalized) -> parseScummVmIni(text)
            normalized.startsWith("{") -> parseJson(text)
            else -> parseCsv(text)
        }
    }

    fun readIniBytes(bytes: ByteArray): List<GameEntry> = parseScummVmIni(decodeText(bytes))

    private fun decodeText(bytes: ByteArray): String = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
            bytes.toString(Charsets.UTF_16LE).removePrefix("\uFEFF")
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
            bytes.toString(Charsets.UTF_16BE).removePrefix("\uFEFF")
        else -> bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun looksLikeIni(text: String): Boolean =
        text.lineSequence().map { it.trim().removePrefix("\uFEFF") }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith(";") }
            ?.let { it.startsWith("[") && it.contains("]") } == true

    /** Reads ScummVM's config format. The INI section name is the launch target used in DPT files. */
    fun parseScummVmIni(text: String): List<GameEntry> {
        val sections = linkedMapOf<String, MutableMap<String, String>>()
        var currentSection: String? = null

        text.lineSequence().forEach { raw ->
            val line = raw.trim().removePrefix("\uFEFF").trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEach

            // Accept ordinary INI headers and headers with trailing inline comments.
            if (line.startsWith("[")) {
                val close = line.indexOf(']')
                if (close > 1) {
                    val name = line.substring(1, close).trim()
                    currentSection = name.takeIf { it.isNotEmpty() }
                    currentSection?.let { sections.putIfAbsent(it, linkedMapOf()) }
                }
                return@forEach
            }

            val separator = line.indexOf('=')
            val section = currentSection
            if (separator > 0 && section != null) {
                val key = line.substring(0, separator).trim().lowercase()
                val value = line.substring(separator + 1).trim()
                sections[section]?.put(key, value)
            }
        }

        val entries = sections.mapNotNull { (target, values) ->
            if (target.equals("scummvm", ignoreCase = true) ||
                target.equals("cloud", ignoreCase = true)) return@mapNotNull null
            val gameId = values["gameid"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = values["description"]?.takeIf { it.isNotBlank() } ?: target
            val sourcePath = values["path"]?.takeIf { it.isNotBlank() }
            GameEntry(
                scummvmId = target,
                title = title,
                enabled = true,
                gameId = gameId,
                sourcePath = sourcePath
            )
        }.distinctBy { it.scummvmId }

        require(entries.isNotEmpty()) {
            val sectionCount = sections.keys.count()
            val gameIdCount = sections.values.count { !it["gameid"].isNullOrBlank() }
            "No game entries found. Read ${text.length} characters, detected $sectionCount INI sections, " +
                "and found $gameIdCount sections with gameid=. Make sure this is ScummVM's scummvm.ini, not another file."
        }
        return entries.validated()
    }

    private fun parseJson(text: String): List<GameEntry> {
        val root = JSONObject(text)
        val array = root.getJSONArray("games")
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                add(GameEntry(
                    scummvmId = item.getString("scummvmId").trim(),
                    title = item.getString("title").trim(),
                    enabled = item.optBoolean("enabled", true)
                ))
            }
        }.validated()
    }

    private fun parseCsv(text: String): List<GameEntry> {
        val rows = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(rows.isNotEmpty()) { "CSV file is empty." }
        val header = rows.first().split(',').map { it.trim().lowercase() }
        val titleIndex = header.indexOf("title")
        val idIndex = header.indexOf("scummvm_id").takeIf { it >= 0 } ?: header.indexOf("scummvmid")
        require(titleIndex >= 0 && idIndex >= 0) {
            "CSV needs title and scummvm_id columns."
        }
        return rows.drop(1).mapNotNull { line ->
            val cols = line.split(',')
            if (cols.size <= maxOf(titleIndex, idIndex)) null
            else GameEntry(cols[idIndex].trim(), cols[titleIndex].trim())
        }.validated()
    }

    private fun List<GameEntry>.validated(): List<GameEntry> {
        require(isNotEmpty()) { "No game entries found." }
        forEach {
            require(it.title.isNotBlank()) { "An imported game has an empty title." }
            require(it.scummvmId.matches(Regex("[A-Za-z0-9_-]+"))) {
                "Invalid ScummVM target: ${it.scummvmId}"
            }
        }
        return distinctBy { it.scummvmId }
    }
}
