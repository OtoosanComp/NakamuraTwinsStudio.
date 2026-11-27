package com.nakamura.respaldousb

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Acceso a la memoria USB a través del permiso que el usuario dio con el selector de Android
 * (Storage Access Framework). Todas las rutas son relativas a la carpeta autorizada.
 */
class Usb(ctx: Context, val treeUri: Uri) {
    private val cr = ctx.contentResolver
    val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    /** UUID del volumen, ej. "1A2B-3C4D" (o "primary" si es la memoria interna). */
    val volumeId: String get() = rootDocId.substringBefore(':')

    private val dirCache = HashMap<String, String>()

    private fun childId(parentId: String, name: String) =
        if (parentId.endsWith(":")) parentId + name else "$parentId/$name"

    fun docId(rel: String): String =
        if (rel.isEmpty()) rootDocId else rel.split('/').fold(rootDocId, ::childId)

    private fun uriOf(docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    fun uri(rel: String): Uri = uriOf(docId(rel))

    private fun relOf(docId: String) = docId.removePrefix(rootDocId).trimStart('/')

    data class Stat(val isDir: Boolean, val size: Long)

    private fun statId(docId: String): Stat? = try {
        cr.query(uriOf(docId), arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) Stat(c.getString(0) == Document.MIME_TYPE_DIR, if (c.isNull(1)) 0 else c.getLong(1))
                else null
            }
    } catch (e: Exception) {
        null
    }

    fun stat(rel: String): Stat? = statId(docId(rel))

    fun isAvailable(): Boolean = stat("")?.isDir == true

    data class Child(val name: String, val isDir: Boolean, val size: Long)

    fun list(rel: String): List<Child> = try {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId(rel))
        cr.query(
            uri,
            arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE),
            null, null, null,
        )?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(Child(c.getString(0), c.getString(1) == Document.MIME_TYPE_DIR, if (c.isNull(2)) 0 else c.getLong(2)))
                }
            }
        } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    /** Crea la carpeta (y sus padres) si no existe y devuelve su id. */
    private fun dirId(rel: String): String {
        if (rel.isEmpty()) return rootDocId
        dirCache[rel]?.let { return it }
        val parent = dirId(rel.substringBeforeLast('/', ""))
        val name = rel.substringAfterLast('/')
        val existing = childId(parent, name)
        val id = if (statId(existing)?.isDir == true) {
            existing
        } else {
            val created = DocumentsContract.createDocument(cr, uriOf(parent), Document.MIME_TYPE_DIR, name)
                ?: throw IOException("No se pudo crear la carpeta $rel en la USB")
            DocumentsContract.getDocumentId(created)
        }
        dirCache[rel] = id
        return id
    }

    fun mkdirs(rel: String) {
        dirId(rel)
    }

    /**
     * Crea un archivo nuevo. Devuelve su Uri y su ruta real: la USB puede cambiar el nombre
     * (caracteres no permitidos, o dos nombres que solo cambian en mayúsculas).
     */
    fun createFile(dirRel: String, name: String): Pair<Uri, String> {
        val uri = DocumentsContract.createDocument(cr, uriOf(dirId(dirRel)), "application/octet-stream", name)
            ?: throw IOException("No se pudo crear $name en la USB")
        return uri to relOf(DocumentsContract.getDocumentId(uri))
    }

    fun delete(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(cr, uri) }
    }

    fun openOut(uri: Uri): OutputStream =
        cr.openOutputStream(uri, "w") ?: throw IOException("No se pudo escribir en la USB")

    fun openIn(rel: String): InputStream =
        cr.openInputStream(uri(rel)) ?: throw IOException("No se pudo leer $rel de la USB")

    companion object {
        /** Primera memoria extraíble montada (USB OTG o tarjeta SD). */
        fun connectedVolume(ctx: Context): StorageVolume? =
            ctx.getSystemService(StorageManager::class.java).storageVolumes
                .firstOrNull { it.isRemovable && it.state == Environment.MEDIA_MOUNTED && it.uuid != null }

        fun volumeById(ctx: Context, uuid: String): StorageVolume? =
            ctx.getSystemService(StorageManager::class.java).storageVolumes
                .firstOrNull { it.uuid.equals(uuid, ignoreCase = true) && it.state == Environment.MEDIA_MOUNTED }

        /** Formato real de la USB: lo dice la tabla de montaje de Android. */
        fun fsType(uuid: String): Pair<UsbFs, String?> {
            for (path in listOf("/proc/self/mounts", "/proc/mounts")) {
                val lines = runCatching { java.io.File(path).readLines() }.getOrNull() ?: continue
                parseFs(lines, uuid)?.let { return it }
            }
            return UsbFs.UNKNOWN to null
        }

        fun parseFs(lines: List<String>, uuid: String): Pair<UsbFs, String>? {
            for (line in lines) {
                val p = line.split(' ')
                if (p.size < 3 || !p[1].endsWith("/$uuid", ignoreCase = true)) continue
                val type = p[2].lowercase()
                if (type.startsWith("fuse") && type != "fuseblk") continue // capa de Android, no el formato
                val fs = when (type) {
                    "vfat", "msdos", "fat" -> UsbFs.FAT32
                    "exfat", "texfat", "sdfat" -> UsbFs.EXFAT
                    "ntfs", "ntfs3", "tntfs", "fuseblk" -> UsbFs.NTFS
                    else -> UsbFs.OTHER
                }
                return fs to type
            }
            return null
        }

        fun totalBytes(ctx: Context, uuid: String): Long? = try {
            volumeById(ctx, uuid)?.directory?.let { StatFs(it.path).totalBytes }
        } catch (e: Exception) {
            null
        }

        /** FAT32 no acepta archivos de 4 GB o más. */
        const val FAT32_MAX = 4L * 1024 * 1024 * 1024 - 1

        /** Espacio libre en la USB, o null si Android no deja consultarlo. */
        fun freeBytes(ctx: Context, uuid: String): Long? = try {
            volumeById(ctx, uuid)?.directory?.let { StatFs(it.path).availableBytes }
        } catch (e: Exception) {
            null
        }
    }
}

/** Formato (sistema de archivos) de la memoria USB. */
enum class UsbFs { FAT32, EXFAT, NTFS, OTHER, UNKNOWN }
