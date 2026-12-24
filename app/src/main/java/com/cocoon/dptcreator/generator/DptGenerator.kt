package com.cocoon.dptcreator.generator

import com.cocoon.dptcreator.data.GameEntry

object DptGenerator {
    private val validId = Regex("[A-Za-z0-9_-]+")
    private val unsafeFilenameChars = Regex("[\\\\/:*?\"<>|]")

    fun content(game: GameEntry): String {
        require(game.title.isNotBlank()) { "Game title cannot be empty." }
        require(validId.matches(game.scummvmId)) {
            "Invalid ScummVM ID: use letters, numbers, underscore or hyphen."
        }
        return "[scummvm_id] ${game.scummvmId}\n"
    }

    /**
     * Strips trailing balanced parenthetical metadata such as `(Windows/English (GB))` or
     * `(CD/DOS/English)` so exported `.dpt` filenames stay concise.
     */
    fun cleanTitle(rawTitle: String): String {
        var current = rawTitle.trim()
        while (current.endsWith(')')) {
            var depth = 0
            var openIndex = -1
            for (i in current.length - 1 downTo 0) {
                when (current[i]) {
                    ')' -> depth++
                    '(' -> {
                        depth--
                        if (depth == 0) {
                            openIndex = i
                            break
                        }
                    }
                }
            }
            if (openIndex <= 0) break
            current = current.substring(0, openIndex).trimEnd()
        }
        return current.ifBlank { rawTitle.trim() }
    }

    fun filename(game: GameEntry): String {
        require(validId.matches(game.scummvmId)) {
            "Invalid ScummVM ID: use letters, numbers, underscore or hyphen."
        }
        val safeTitle = cleanTitle(game.title)
            .replace(unsafeFilenameChars, "_")
            .trim()
            .trimEnd('.')
        require(safeTitle.isNotBlank()) { "Game title cannot be used as a filename." }
        return if (safeTitle.endsWith("[${game.scummvmId}]", ignoreCase = true)) {
            "$safeTitle.dpt"
        } else {
            "$safeTitle [${game.scummvmId}].dpt"
        }
    }
}
