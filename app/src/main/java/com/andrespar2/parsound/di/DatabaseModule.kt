package com.andrespar2.parsound.di

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.andrespar2.parsound.data.local.AnalysisDao
import com.andrespar2.parsound.data.local.ParSoundDatabase
import com.andrespar2.parsound.data.local.PlaylistDao
import com.andrespar2.parsound.data.local.HistoryDao
import com.andrespar2.parsound.data.local.SongDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    /** Conserva biblioteca, listas e historial al anadir metadatos de escaneo y analisis DJ. */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE songs ADD COLUMN modifiedAt INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE songs ADD COLUMN sizeBytes INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS song_analysis (" +
                    "songId INTEGER NOT NULL, bpm REAL NOT NULL, beatPhaseMs INTEGER NOT NULL, " +
                    "keyRoot INTEGER NOT NULL, keyMode INTEGER NOT NULL, camelot TEXT NOT NULL, " +
                    "energy REAL NOT NULL, introMs INTEGER NOT NULL, outroMs INTEGER NOT NULL, " +
                    "mixInMs INTEGER NOT NULL, mixOutMs INTEGER NOT NULL, analyzedAt INTEGER NOT NULL, " +
                    "version INTEGER NOT NULL, PRIMARY KEY(songId))"
            )
        }
    }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): ParSoundDatabase =
        Room.databaseBuilder(context, ParSoundDatabase::class.java, "parsound.db")
            .addMigrations(MIGRATION_3_4)
            .fallbackToDestructiveMigration()
            .build()

    @Provides
    fun provideSongDao(database: ParSoundDatabase): SongDao = database.songDao()

    @Provides
    fun providePlaylistDao(database: ParSoundDatabase): PlaylistDao = database.playlistDao()

    @Provides
    fun provideHistoryDao(database: ParSoundDatabase): HistoryDao = database.historyDao()

    @Provides
    fun provideAnalysisDao(database: ParSoundDatabase): AnalysisDao = database.analysisDao()
}
