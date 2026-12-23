package com.cocoon.dptcreator.data

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(entities = [GameEntry::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun gameDao(): GameDao
}
