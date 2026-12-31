package com.andrespar2.parsound.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AnalysisDao {
    @Query("SELECT * FROM song_analysis WHERE songId = :songId LIMIT 1")
    suspend fun get(songId: Long): SongAnalysisEntity?

    @Query("SELECT * FROM song_analysis")
    suspend fun getAll(): List<SongAnalysisEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(analysis: SongAnalysisEntity)

    @Query("DELETE FROM song_analysis WHERE songId = :songId")
    suspend fun delete(songId: Long)

    @Query("DELETE FROM song_analysis WHERE songId NOT IN (SELECT id FROM songs)")
    suspend fun pruneOrphans()

    @Query("DELETE FROM song_analysis")
    suspend fun clear()

    @Query("SELECT COUNT(*) FROM song_analysis")
    fun countFlow(): Flow<Int>
}
