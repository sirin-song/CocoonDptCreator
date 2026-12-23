package com.cocoon.dptcreator.generator

import com.cocoon.dptcreator.data.GameEntry

object DptGenerator {
    private val validId = Regex("[A-Za-z0-9_-]+")

    fun content(game: GameEntry): String {
        require(game.title.isNotBlank()) { "Game title cannot be empty." }
        require(validId.matches(game.scummvmId)) {
            "Invalid ScummVM ID: use letters, numbers, underscore or hyphen."
        }
        return "[scummvm_id] ${game.scummvmId}\n"
    }

    fun filename(game: GameEntry): String {
        val safe = game.title
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .trimEnd('.')
        require(safe.isNotBlank()) { "Game title cannot be used as a filename." }
        return "$safe.dpt"
    }
}
