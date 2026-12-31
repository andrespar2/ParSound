package com.andrespar2.parsound.data.artwork

import android.content.Context
import android.net.Uri
import com.andrespar2.parsound.data.local.SongDao
import java.io.File

/**
 * Almacen persistente de portadas extraidas de los archivos.
 * Antes se guardaban en cacheDir, que Android puede purgar al cerrar la app;
 * ahora viven en filesDir, que solo se elimina al desinstalar.
 */
object ArtworkStore {
    private const val FOLDER = "artwork"

    fun directory(context: Context): File =
        File(context.filesDir, FOLDER).apply { mkdirs() }

    fun fileFor(context: Context, songId: Long): File =
        File(directory(context), "$songId.jpg")

    fun save(context: Context, songId: Long, bytes: ByteArray): String? = runCatching {
        val file = fileFor(context, songId)
        if (!file.exists() || file.length() != bytes.size.toLong()) {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        }
        Uri.fromFile(file).toString()
    }.getOrNull()

    fun exists(path: String?): Boolean {
        if (path.isNullOrBlank() || !path.startsWith("file://")) return false
        val file = File(Uri.parse(path).path ?: return false)
        return file.exists() && file.length() > 0L
    }

    /**
     * Mueve las portadas de la antigua cache a almacenamiento persistente y
     * actualiza las rutas guardadas en Room. Es idempotente.
     */
    suspend fun migrateFromCache(context: Context, songDao: SongDao) {
        val legacy = File(context.cacheDir, FOLDER)
        val target = directory(context)
        runCatching {
            if (legacy.exists() && legacy.isDirectory) {
                legacy.listFiles()?.forEach { old ->
                    val dest = File(target, old.name)
                    if (!dest.exists() || dest.length() != old.length()) {
                        runCatching {
                            old.copyTo(dest, overwrite = true)
                        }
                    }
                    if (dest.exists() && dest.length() == old.length()) {
                        old.delete()
                    }
                }
                runCatching { if (legacy.listFiles()?.isEmpty() == true) legacy.delete() }
            }
        }
        val legacyPrefix = Uri.fromFile(legacy).toString().trimEnd('/') + "/"
        val newPrefix = Uri.fromFile(target).toString().trimEnd('/') + "/"
        runCatching { songDao.migrateArtworkPath(legacyPrefix, newPrefix) }
    }

    /** Borra portadas huerfanas que ya no pertenecen a ninguna cancion. */
    fun pruneOrphans(context: Context, keepSongIds: Set<Long>) {
        runCatching {
            directory(context).listFiles()?.forEach { file ->
                val id = file.name.substringBefore('.').toLongOrNull()
                if (id == null || id !in keepSongIds) {
                    if (file.name.endsWith(".tmp") ||
                        System.currentTimeMillis() - file.lastModified() > 60_000
                    ) {
                        file.delete()
                    }
                }
            }
        }
    }
}
