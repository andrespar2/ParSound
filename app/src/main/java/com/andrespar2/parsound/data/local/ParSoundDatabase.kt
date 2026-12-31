package com.andrespar2.parsound.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        SongEntity::class,
        PlaylistEntity::class,
        PlaylistSongEntity::class,
        HistoryEntity::class,
        SongAnalysisEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class ParSoundDatabase : RoomDatabase() {
    abstract fun songDao(): SongDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun historyDao(): HistoryDao
    abstract fun analysisDao(): AnalysisDao
}
