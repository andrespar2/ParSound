package com.andrespar2.parsound.scanner

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.andrespar2.parsound.data.artwork.ArtworkStore
import com.andrespar2.parsound.data.local.AnalysisDao
import com.andrespar2.parsound.data.local.SongDao
import com.andrespar2.parsound.data.local.SongEntity
import com.andrespar2.parsound.data.lyrics.LyricsExtractor
import com.andrespar2.parsound.data.prefs.FolderConfig
import com.andrespar2.parsound.data.prefs.ParSoundPreferences
import com.andrespar2.parsound.util.Ids
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

sealed interface ScanState {
    data object Idle : ScanState
    data object NoFolders : ScanState
    data class Scanning(
        val folder: String = "",
        val filesFound: Int = 0,
        val filesProcessed: Int = 0,
        val added: Int = 0,
        val updated: Int = 0,
        val removed: Int = 0,
        val unchanged: Int = 0,
        val errors: Int = 0
    ) : ScanState
    data class Completed(
        val songs: Int,
        val errors: Int,
        val durationMs: Long,
        val cancelled: Boolean = false,
        val added: Int = 0,
        val updated: Int = 0,
        val removed: Int = 0,
        val unchanged: Int = 0
    ) : ScanState
}

private val AUDIO_EXTENSIONS = setOf(
    "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "mp4", "m4b", "wma", "aiff", "aif"
)

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

@Singleton
class LibraryScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val songDao: SongDao,
    private val analysisDao: AnalysisDao,
    private val preferences: ParSoundPreferences
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<ScanState>(ScanState.Idle)
    val state: StateFlow<ScanState> = _state.asStateFlow()

    private var scanJob: Job? = null
    @Volatile
    private var lastKnownSongCount = 0

    init {
        // Mueve las portadas antiguas de cacheDir a filesDir en segundo plano y
        // recupera las que se hubieran perdido por la antigua cache sin rescanear.
        scope.launch {
            runCatching { ArtworkStore.migrateFromCache(context, songDao) }
            runCatching { repairMissingArtwork() }
        }
    }

    /**
     * Recupera portadas extraidas que falten (por ejemplo, borradas por el
     * sistema cuando estaban en cacheDir) leyendo solo la imagen incrustada,
     * sin volver a analizar metadatos ni requerir un escaneo completo.
     */
    suspend fun repairMissingArtwork(): Int = withContext(Dispatchers.IO) {
        val songs = runCatching { songDao.getAllOnce() }.getOrDefault(emptyList())
        var repaired = 0
        for (song in songs) {
            val artwork = song.artworkUri
            val missing = artwork.isNullOrBlank() ||
                (artwork.startsWith("file://") && !ArtworkStore.exists(artwork))
            if (!missing) continue
            if (song.uri.isBlank()) continue
            if (artwork != null && artwork.startsWith("content://")) continue
            val recovered = extractEmbeddedArtworkUri(Uri.parse(song.uri), song.id) ?: continue
            songDao.updateArtwork(song.id, recovered)
            repaired++
        }
        repaired
    }

    private fun extractEmbeddedArtworkUri(uri: Uri, id: Long): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val embedded = retriever.embeddedPicture
            if (embedded != null && embedded.isNotEmpty()) {
                ArtworkStore.save(context, id, embedded)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun scanAllFolders() {
        if (scanJob?.isActive == true) return
        scanJob = scope.launch {
            scanInternal()
        }
    }

    fun cancel() {
        scanJob?.cancel()
        scanJob = null
        val previous = _state.value
        _state.value = ScanState.Completed(
            songs = lastKnownSongCount,
            errors = (previous as? ScanState.Scanning)?.errors ?: 0,
            durationMs = 0,
            cancelled = true
        )
    }

    private data class FoundFile(
        val file: DocumentFile,
        val relativeFolder: String,
        val lrcDoc: DocumentFile?,
        val coverDoc: DocumentFile?
    )

    private class FolderCounter {
        var added = 0
        var updated = 0
        var unchanged = 0
    }

    private suspend fun scanInternal() {
        val start = System.currentTimeMillis()
        val folders = preferences.foldersOnce()
        if (folders.isEmpty()) {
            _state.value = ScanState.NoFolders
            return
        }

        runCatching { ArtworkStore.migrateFromCache(context, songDao) }
        _state.value = ScanState.Scanning()
        val existingAll = songDao.getAllOnce()
        lastKnownSongCount = existingAll.size
        val existingByUri = existingAll.associateBy { it.uri }
        var totalErrors = 0
        var added = 0
        var updated = 0
        var removed = 0
        var unchanged = 0
        var processedTotal = 0
        var foundTotal = 0
        val seenFingerprints = mutableSetOf<String>()
        val seenIds = mutableSetOf<Long>()

        try {
            for (folder in folders) {
                val counter = FolderCounter()
                val folderExisting = existingAll.filter { it.folderUri == folder.uri }
                val folderFoundBase = foundTotal
                val processedBase = processedTotal
                val errorsBase = totalErrors
                try {
                    val scanned = withContext(Dispatchers.IO) {
                        scanFolder(
                            folder = folder,
                            existingByUri = existingByUri,
                            existingInFolder = folderExisting,
                            seenIds = seenIds,
                            seenFingerprints = seenFingerprints,
                            counter = counter
                        ) { folderName, foundInFolder, processedInFolder, errors ->
                            processedTotal = processedBase + processedInFolder
                            totalErrors = errorsBase + errors
                            _state.value = ScanState.Scanning(
                                folder = folderName,
                                filesFound = folderFoundBase + foundInFolder,
                                filesProcessed = processedTotal,
                                added = added + counter.added,
                                updated = updated + counter.updated,
                                removed = removed,
                                unchanged = unchanged + counter.unchanged,
                                errors = totalErrors
                            )
                        }
                    }
                    foundTotal = folderFoundBase + scanned.totalFound
                    if (scanned.changed.isNotEmpty()) {
                        songDao.insertAll(scanned.changed)
                    }
                    val keepIds = scanned.current.map { it.id }
                    val removedInFolder = folderExisting.count { it.id !in keepIds }
                    if (removedInFolder > 0) {
                        songDao.deleteMissingInFolder(folder.uri, keepIds)
                    }
                    added += scanned.added
                    updated += scanned.updated
                    removed += removedInFolder
                    unchanged += scanned.unchanged
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Permiso revocado, carpeta eliminada o proveedor no disponible:
                    // se conserva lo ya indexado y se continua con las demas carpetas.
                    totalErrors = errorsBase + 1
                }
            }

            songDao.prunePlaylistSongs()
            songDao.pruneHistory()
            runCatching { analysisDao.pruneOrphans() }
            val alive = songDao.getAllOnce().map { it.id }.toSet()
            ArtworkStore.pruneOrphans(context, alive)
            preferences.setLastScan(System.currentTimeMillis())
            val finalCount = songDao.count()
            lastKnownSongCount = finalCount
            _state.value = ScanState.Completed(
                songs = finalCount,
                errors = totalErrors,
                durationMs = System.currentTimeMillis() - start,
                added = added,
                updated = updated,
                removed = removed,
                unchanged = unchanged
            )
        } catch (cancelled: CancellationException) {
            _state.value = ScanState.Completed(
                songs = runCatching { songDao.count() }.getOrDefault(0),
                errors = totalErrors,
                durationMs = System.currentTimeMillis() - start,
                cancelled = true,
                added = added,
                updated = updated,
                removed = removed,
                unchanged = unchanged
            )
            throw cancelled
        } catch (error: Exception) {
            _state.value = ScanState.Completed(
                songs = runCatching { songDao.count() }.getOrDefault(0),
                errors = totalErrors + 1,
                durationMs = System.currentTimeMillis() - start,
                added = added,
                updated = updated,
                removed = removed,
                unchanged = unchanged
            )
        }
    }

    private data class FolderScan(
        val current: List<SongEntity>,
        val changed: List<SongEntity>,
        val added: Int,
        val updated: Int,
        val unchanged: Int,
        val totalFound: Int
    )

    private suspend fun scanFolder(
        folder: FolderConfig,
        existingByUri: Map<String, SongEntity>,
        existingInFolder: List<SongEntity>,
        seenIds: MutableSet<Long>,
        seenFingerprints: MutableSet<String>,
        counter: FolderCounter,
        onProgress: (String, Int, Int, Int) -> Unit
    ): FolderScan = withContext(Dispatchers.IO) {
        val treeUri = Uri.parse(folder.uri)
        val canRead = context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission
        }
        if (!canRead) {
            throw SecurityException("Permiso revocado para ${folder.name}")
        }
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("No se pudo abrir ${folder.name}")
        val rootDocId = runCatching {
            android.provider.DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrDefault("")

        // 1. Recorrido rapido del arbol: solo lista nombres, fechas y tamanos.
        val foundFiles = ArrayList<FoundFile>()
        val queue = ArrayDeque<Pair<DocumentFile, Int>>()
        queue.add(root to 0)
        var errors = 0
        var visited = 0
        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (dir, depth) = queue.removeFirst()
            if (depth > 16) continue
            val children = runCatching { dir.listFiles() }.getOrElse {
                errors++
                emptyArray()
            }
            val audioFiles = children.filter { it.isFile && isAudio(it.name, it.type) }
            val lrcFiles = children.filter { it.isFile && it.name?.endsWith(".lrc", true) == true }
            val cover = children.firstOrNull {
                it.isFile && isImage(it.name, it.type) &&
                    it.name?.substringBeforeLast('.')?.lowercase() in setOf("cover", "folder", "albumart", "front")
            }
            if (audioFiles.isNotEmpty()) {
                val folderRelative = relativeFolder(dir, rootDocId, folder.name)
                val lrcByBase = lrcFiles.associateBy {
                    it.name?.substringBeforeLast('.')?.lowercase().orEmpty()
                }
                for (file in audioFiles) {
                    if (visited >= 30_000) break
                    visited++
                    val name = file.name ?: continue
                    val base = name.substringBeforeLast('.').lowercase()
                    foundFiles.add(FoundFile(file, folderRelative, lrcByBase[base], cover))
                }
            }
            children.filter { it.isDirectory && it.name?.startsWith(".") != true }
                .forEach { queue.add(it to depth + 1) }
        }

        // 2. Comparacion con la base de datos: solo se analiza lo nuevo o cambiado.
        val current = ArrayList<SongEntity>(foundFiles.size)
        val changed = ArrayList<SongEntity>()
        val claimedMovedIds = mutableSetOf<Long>()
        var processed = 0
        var foundInFolder = 0

        for (found in foundFiles) {
            coroutineContext.ensureActive()
            val file = found.file
            val uri = file.uri.toString()
            val name = file.name ?: continue
            val existing = existingByUri[uri]
            val lastModified = runCatching { file.lastModified() }.getOrDefault(0L)
            val size = runCatching { file.length() }.getOrDefault(0L)
            val lrcText = found.lrcDoc?.let { readText(it.uri) }

            val fileUnchanged = existing != null &&
                ((existing.modifiedAt.takeIf { it > 0L } ?: existing.addedAt) == lastModified) &&
                (existing.sizeBytes == 0L || existing.sizeBytes == size)

            try {
                if (existing != null && fileUnchanged) {
                    var kept = existing
                    var touched = false
                    // Un .lrc editado no obliga a releer el audio.
                    if (lrcText != null && lrcText != existing.lrc) {
                        kept = kept.copy(lrc = lrcText)
                        touched = true
                    }
                    // Repara portadas antiguas que apuntaban a un archivo inexistente.
                    val artwork = kept.artworkUri
                    if (artwork != null && artwork.startsWith("file://") && !ArtworkStore.exists(artwork)) {
                        val repaired = extractEmbeddedArtwork(file, kept.id) ?: found.coverDoc?.uri?.toString()
                        if (repaired != null) {
                            kept = kept.copy(artworkUri = repaired)
                            touched = true
                        }
                    }
                    val fingerprint = fingerprintOf(kept)
                    if (!seenFingerprints.add(fingerprint)) {
                        processed++
                        foundInFolder++
                        continue
                    }
                    current.add(kept)
                    seenIds.add(kept.id)
                    if (touched) {
                        changed.add(kept)
                        counter.updated++
                    } else {
                        counter.unchanged++
                    }
                } else {
                    // Archivo nuevo o modificado. Si un archivo desaparecido coincide
                    // por nombre y tamano en la misma carpeta, se trata como movido
                    // y conserva su id (listas e historial siguen apuntando a el).
                    val movedFrom = if (existing == null) {
                        existingInFolder.firstOrNull { candidate ->
                            candidate.id !in seenIds &&
                                candidate.id !in claimedMovedIds &&
                                candidate.fileName == name &&
                                size > 0L && candidate.sizeBytes == size
                        }
                    } else null
                    val songId = movedFrom?.id ?: Ids.forUri(uri)
                    val reuseArtwork = movedFrom?.artworkUri?.takeIf { it.startsWith("file://") && ArtworkStore.exists(it) }
                    val song = readSong(
                        file = file,
                        folderName = found.relativeFolder,
                        folderUri = folder.uri,
                        lrc = lrcText,
                        folderCover = found.coverDoc,
                        existing = movedFrom ?: existing,
                        forcedId = songId,
                        reuseArtwork = reuseArtwork
                    )
                    if (song != null) {
                        if (movedFrom != null) claimedMovedIds.add(movedFrom.id)
                        val fingerprint = fingerprintOf(song)
                        if (seenFingerprints.add(fingerprint)) {
                            current.add(song)
                            changed.add(song)
                            seenIds.add(song.id)
                            if (movedFrom != null) {
                                counter.updated++
                            } else if (existing != null) {
                                counter.updated++
                            } else {
                                counter.added++
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                errors++
            }
            processed++
            foundInFolder++
            if (processed % 5 == 0 || processed == 1) {
                onProgress(folder.name, foundInFolder, processed, errors)
            }
        }
        onProgress(folder.name, foundInFolder, processed, errors)
        FolderScan(
            current = current,
            changed = changed,
            added = counter.added,
            updated = counter.updated,
            unchanged = counter.unchanged,
            totalFound = foundFiles.size
        )
    }

    private fun fingerprintOf(song: SongEntity): String = buildString {
        append(song.title.lowercase().trim())
        append('|').append(song.artist.lowercase().trim())
        append('|').append(song.album.lowercase().trim())
        append('|').append(song.durationMs / 1000)
    }

    private fun relativeFolder(dir: DocumentFile, rootDocId: String, rootName: String): String {
        val docId = runCatching {
            android.provider.DocumentsContract.getDocumentId(dir.uri)
        }.getOrNull().orEmpty()
        val relative = if (rootDocId.isNotEmpty() && docId.startsWith(rootDocId)) {
            docId.removePrefix(rootDocId).trim('/', '\\', ':')
        } else {
            ""
        }
        if (relative.isBlank()) return rootName
        return "$rootName/$relative"
    }

    private fun extractEmbeddedArtwork(file: DocumentFile, id: Long): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, file.uri)
            val embedded = retriever.embeddedPicture
            if (embedded != null && embedded.isNotEmpty()) {
                ArtworkStore.save(context, id, embedded)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readSong(
        file: DocumentFile,
        folderName: String,
        folderUri: String,
        lrc: String?,
        folderCover: DocumentFile?,
        existing: SongEntity?,
        forcedId: Long?,
        reuseArtwork: String?
    ): SongEntity? {
        val uri = file.uri.toString()
        val fileName = file.name ?: return null
        val fallbackTitle = fileName.substringBeforeLast('.').trim().ifBlank { "Sin título" }
        val id = forcedId ?: Ids.forUri(uri)
        val retriever = MediaMetadataRetriever()
        var title = existing?.title ?: fallbackTitle
        var artist = existing?.artist ?: "Artista desconocido"
        var album = existing?.album ?: "Álbum desconocido"
        var duration = existing?.durationMs ?: 0L
        var track = existing?.trackNumber ?: 0
        var year: Int? = existing?.year
        var genre: String? = existing?.genre
        var artwork: String? = reuseArtwork ?: existing?.artworkUri?.takeIf {
            it.startsWith("file://") && ArtworkStore.exists(it)
        }

        try {
            retriever.setDataSource(context, file.uri)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()?.takeIf { it.isNotBlank() } ?: fallbackTitle
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Artista desconocido"
            album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Álbum desconocido"
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            track = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                ?.substringBefore('/')?.toIntOrNull() ?: 0
            year = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                ?.take(4)?.toIntOrNull()
            genre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                ?.replace("\u0000", "")?.trim()?.takeIf { it.isNotBlank() }

            if (reuseArtwork == null) {
                val embedded = retriever.embeddedPicture
                if (embedded != null && embedded.isNotEmpty()) {
                    artwork = ArtworkStore.save(context, id, embedded) ?: artwork
                }
            }
        } catch (_: Exception) {
            // Archivo dañado o formato no legible: se conservan los datos previos o del nombre.
        } finally {
            runCatching { retriever.release() }
        }

        if (duration <= 0) {
            duration = runCatching { file.length() }.getOrDefault(0L) / 32
        }

        if (artwork == null && folderCover != null) {
            artwork = folderCover.uri.toString()
        }

        val embeddedLyrics = if (lrc.isNullOrBlank()) {
            runCatching { LyricsExtractor.extract(context, file.uri, fileName) }.getOrNull()
        } else null

        return SongEntity(
            id = id,
            uri = uri,
            title = title,
            artist = artist,
            album = album,
            albumKey = "$album|$artist",
            durationMs = duration,
            artworkUri = artwork,
            trackNumber = track,
            year = year,
            genre = genre,
            folder = folderName,
            folderUri = folderUri,
            fileName = fileName,
            lrc = lrc ?: embeddedLyrics ?: existing?.lrc,
            isFavorite = existing?.isFavorite ?: false,
            addedAt = existing?.addedAt?.takeIf { it > 0L } ?: file.lastModified(),
            modifiedAt = file.lastModified(),
            sizeBytes = file.length()
        )
    }

    private fun readText(uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (total < 512 * 1024) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                total += read
            }
            String(output.toByteArray(), Charsets.UTF_8)
        }
    }.getOrNull()

    private fun isAudio(name: String?, mime: String?): Boolean {
        if (mime?.startsWith("audio/") == true) return true
        val ext = name?.substringAfterLast('.', "")?.lowercase() ?: return false
        if (ext in AUDIO_EXTENSIONS) return true
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.startsWith("audio/") == true
    }

    private fun isImage(name: String?, mime: String?): Boolean {
        if (mime?.startsWith("image/") == true) return true
        val ext = name?.substringAfterLast('.', "")?.lowercase() ?: return false
        return ext in IMAGE_EXTENSIONS
    }

    /**
     * Importacion incremental desde MediaStore. Ademas guarda la portada del
     * album en almacenamiento persistente para que no dependa de la cache del
     * proveedor multimedia.
     */
    suspend fun importFromMediaStore(): Int = withContext(Dispatchers.IO) {
        val supportsGenre = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.YEAR)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            if (supportsGenre) add(MediaStore.Audio.Media.GENRE)
        }.toTypedArray()
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val existingAll = songDao.getAllOnce()
            .filter { it.folderUri == MEDIASTORE_FOLDER }
            .associateBy { it.uri }
        val result = ArrayList<SongEntity>()
        val fingerprints = mutableSetOf<String>()
        var added = 0
        var updated = 0
        var unchanged = 0

        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            null,
            "${MediaStore.Audio.Media.TITLE} ASC"
        )?.use { cursor ->
            fun column(name: String) = cursor.getColumnIndex(name)
            val idCol = column(MediaStore.Audio.Media._ID)
            val titleCol = column(MediaStore.Audio.Media.TITLE)
            val artistCol = column(MediaStore.Audio.Media.ARTIST)
            val albumCol = column(MediaStore.Audio.Media.ALBUM)
            val albumIdCol = column(MediaStore.Audio.Media.ALBUM_ID)
            val durationCol = column(MediaStore.Audio.Media.DURATION)
            val trackCol = column(MediaStore.Audio.Media.TRACK)
            val yearCol = column(MediaStore.Audio.Media.YEAR)
            val nameCol = column(MediaStore.Audio.Media.DISPLAY_NAME)
            val sizeCol = column(MediaStore.Audio.Media.SIZE)
            val modifiedCol = column(MediaStore.Audio.Media.DATE_MODIFIED)
            val genreCol = if (supportsGenre) column(MediaStore.Audio.Media.GENRE) else -1

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val contentUri = Uri.withAppendedPath(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toString()
                )
                val uri = contentUri.toString()
                val albumId = cursor.getLong(albumIdCol)
                val albumArtUri = Uri.withAppendedPath(
                    Uri.parse("content://media/external/audio/albumart"), albumId.toString()
                ).toString()
                val title = cursor.getString(titleCol) ?: "Sin título"
                val artist = cursor.getString(artistCol)?.takeIf { it != "<unknown>" } ?: "Artista desconocido"
                val album = cursor.getString(albumCol)?.takeIf { it != "<unknown>" } ?: "Álbum desconocido"
                val duration = cursor.getLong(durationCol)
                val fingerprint = "${title.lowercase()}|${artist.lowercase()}|${album.lowercase()}|${duration / 1000}"
                if (!fingerprints.add(fingerprint)) continue
                val fileName = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) {
                    cursor.getLong(modifiedCol) * 1000L
                } else 0L
                val existing = existingAll[uri]
                val unchangedRow = existing != null &&
                    existing.uri == uri &&
                    (existing.sizeBytes == 0L || existing.sizeBytes == size) &&
                    (modified == 0L || existing.modifiedAt == modified) &&
                    existing.durationMs == duration &&
                    existing.title == title &&
                    existing.artist == artist &&
                    existing.album == album &&
                    (existing.artworkUri == null || !existing.artworkUri.startsWith("file://") ||
                        ArtworkStore.exists(existing.artworkUri))
                if (unchangedRow && existing != null) {
                    result.add(existing)
                    unchanged++
                    continue
                }
                val songId = Ids.forUri(uri)
                val artwork = persistMediaStoreArtwork(songId, albumArtUri)
                result.add(
                    SongEntity(
                        id = songId,
                        uri = uri,
                        title = title,
                        artist = artist,
                        album = album,
                        albumKey = "$album|$artist",
                        durationMs = duration,
                        artworkUri = artwork,
                        trackNumber = if (trackCol >= 0) cursor.getInt(trackCol) % 1000 else 0,
                        year = if (yearCol >= 0 && !cursor.isNull(yearCol)) cursor.getInt(yearCol) else null,
                        genre = if (genreCol >= 0 && !cursor.isNull(genreCol)) cursor.getString(genreCol) else null,
                        folder = "Almacenamiento del dispositivo",
                        folderUri = MEDIASTORE_FOLDER,
                        fileName = fileName,
                        isFavorite = existing?.isFavorite ?: false,
                        addedAt = existing?.addedAt?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        modifiedAt = modified,
                        sizeBytes = size
                    )
                )
                if (existing != null) updated++ else added++
            }
        }
        // Se insertan solo las filas nuevas o modificadas.
        val pending = result.filter { row -> existingAll[row.uri] != row }
        if (pending.isNotEmpty()) songDao.insertAll(pending)
        val keepIds = result.map { it.id }
        val removedCount = existingAll.values.count { it.id !in keepIds }
        if (removedCount > 0 || existingAll.isNotEmpty()) {
            songDao.deleteMissingInFolder(MEDIASTORE_FOLDER, keepIds)
        }
        songDao.prunePlaylistSongs()
        songDao.pruneHistory()
        runCatching { analysisDao.pruneOrphans() }
        ArtworkStore.pruneOrphans(context, songDao.getAllOnce().map { it.id }.toSet())
        _state.value = ScanState.Completed(
            songs = songDao.count(),
            errors = 0,
            durationMs = 0,
            added = added,
            updated = updated,
            removed = removedCount,
            unchanged = unchanged
        )
        result.size
    }

    private fun persistMediaStoreArtwork(songId: Long, albumArtUri: String): String {
        val persisted = ArtworkStore.fileFor(context, songId)
        if (ArtworkStore.exists(Uri.fromFile(persisted).toString())) {
            return Uri.fromFile(persisted).toString()
        }
        return runCatching {
            context.contentResolver.openInputStream(Uri.parse(albumArtUri))?.use { input ->
                val bytes = input.readBytes()
                if (bytes.isNotEmpty()) {
                    ArtworkStore.save(context, songId, bytes) ?: albumArtUri
                } else albumArtUri
            } ?: albumArtUri
        }.getOrDefault(albumArtUri)
    }

    companion object {
        const val MEDIASTORE_FOLDER = "mediastore://all"
    }
}
