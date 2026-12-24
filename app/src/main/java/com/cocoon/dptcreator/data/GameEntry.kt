package com.cocoon.dptcreator.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "games")
data class GameEntry(
    @PrimaryKey val scummvmId: String,
    val title: String,
    val enabled: Boolean = true,
    val gameId: String? = null,
    val sourcePath: String? = null
)
