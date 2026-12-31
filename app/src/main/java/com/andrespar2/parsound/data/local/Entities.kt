package com.andrespar2.parsound.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "songs",
    indices = [Index(value = ["uri"], unique = true), Index("title"), Index("artist"), Index("albumKey")]
)
data class SongEntity(
    @PrimaryKey val id: Long,
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumKey: String,
    val durationMs: Long,
    val artworkUri: String?,
    val trackNumber: Int = 0,
    val year: Int? = null,
    val genre: String? = null,
    val folder: String = "",
    val folderUri: String = "",
    val fileName: String = "",
    val lrc: String? = null,
    val isFavorite: Boolean = false,
    val addedAt: Long = 0L,
    val modifiedAt: Long = 0L,
    val sizeBytes: Long = 0L
)

/**
 * Resultado del analisis musical local de una cancion para el DJ virtual.
 * Los tiempos se guardan en milisegundos y se cuantizan a beats/compases.
 */
@Entity(tableName = "song_analysis")
data class SongAnalysisEntity(
    @PrimaryKey val songId: Long,
    val bpm: Float = 0f,
    val beatPhaseMs: Long = 0L,
    val keyRoot: Int = 0,
    val keyMode: Int = 0,
    val camelot: String = "",
    val energy: Float = 0f,
    val introMs: Long = 0L,
    val outroMs: Long = 0L,
    val mixInMs: Long = 0L,
    val mixOutMs: Long = 0L,
    val analyzedAt: Long = 0L,
    val version: Int = 1
) {
    val validBpm: Float get() = if (bpm in 50f..220f) bpm else 0f
}

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "playlist_songs", primaryKeys = ["playlistId", "songId"])
data class PlaylistSongEntity(
    val playlistId: Long,
    val songId: Long,
    val position: Int
)

@Entity(tableName = "history", indices = [Index("playedAt")])
data class HistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songId: Long,
    val playedAt: Long = System.currentTimeMillis()
)

data class AlbumSummary(
    val albumKey: String,
    val album: String,
    val artist: String,
    val artworkUri: String?,
    val songCount: Int,
    val durationMs: Long
)

data class ArtistSummary(
    val artist: String,
    val artworkUri: String?,
    val songCount: Int,
    val durationMs: Long
)

data class GenreSummary(
    val genre: String,
    val songCount: Int
)

data class FolderSummary(
    val folder: String,
    val folderUri: String,
    val songCount: Int
)

data class PlaylistSummary(
    val id: Long,
    val name: String,
    val createdAt: Long,
    val songCount: Int
)
