package com.nakamura.respaldousb

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/** Carpeta de la USB donde se guardan todos los respaldos. */
const val BASE_DIR = "RespaldosTelefono"

enum class Category(val folder: String) {
    IMAGENES("Imagenes"),
    VIDEOS("Videos"),
    AUDIO("Audio"),
    DOCUMENTOS("Documentos"),
    APKS("APKs");

    companion object {
        private val byExt: Map<String, Category> = buildMap {
            listOf(
                "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng",
                "tif", "tiff", "raw", "cr2", "nef", "arw",
            ).forEach { put(it, IMAGENES) }
            listOf(
                "mp4", "mkv", "mov", "3gp", "3g2", "avi", "webm", "m4v", "ts", "mts", "wmv", "flv",
            ).forEach { put(it, VIDEOS) }
            listOf(
                "mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr", "awb",
                "mid", "midi", "wma", "3ga",
            ).forEach { put(it, AUDIO) }
            listOf(
                "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt",
                "rtf", "csv", "md", "epub", "zip", "rar", "7z", "psd", "ai", "cdr", "svg", "dwg",
                "dxf", "xd", "fig", "sketch", "indd", "blend", "kra", "procreate", "vcf",
            ).forEach { put(it, DOCUMENTOS) }
            listOf("apk", "apks", "xapk", "apkm").forEach { put(it, APKS) }
        }

        fun forFile(name: String): Category? = byExt[name.substringAfterLast('.', "").lowercase(Locale.ROOT)]
    }
}

/**
 * Un renglón del índice de un respaldo.
 *  - kind 'F': archivo del teléfono. origin = ruta relativa al almacenamiento interno (ej. DCIM/Camera/IMG_1.jpg)
 *  - kind 'A': parte de una app instalada. origin = "paquete/nombre.apk", extra = nombre visible de la app
 * snap + usbRel dicen dónde está la copia dentro de RespaldosTelefono/ (puede ser un respaldo anterior).
 */
data class Entry(
    val kind: Char,
    val category: Category,
    val origin: String,
    val snap: String,
    val usbRel: String,
    val size: Long,
    val mtime: Long,
    val extra: String = "",
) {
    val key: String get() = "$kind|$origin|$size|${mtime / 1000}"
    val usbPath: String get() = "$BASE_DIR/$snap/$usbRel"
    val pkg: String get() = origin.substringBefore('/')
}

/** Índice (respaldo.tsv) que se guarda dentro de cada carpeta de respaldo. */
object Manifest {
    const val FILE = "respaldo.tsv"

    data class Info(
        val snap: String,
        val complete: Boolean,
        val date: String,
        val name: String,
        val entries: List<Entry>,
    )

    fun write(out: OutputStream, info: Info) {
        out.bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("#respaldo-usb\t1\n")
            w.write("#estado\t${if (info.complete) "COMPLETO" else "INCOMPLETO"}\n")
            w.write("#fecha\t${clean(info.date)}\n")
            w.write("#nombre\t${clean(info.name)}\n")
            w.write("#tipo\tcategoria\torigen\tcarpeta\truta\ttamano\tfecha_mod\tetiqueta\n")
            for (e in info.entries) {
                w.write(
                    listOf(e.kind, e.category.name, e.origin, e.snap, e.usbRel, e.size, e.mtime, e.extra)
                        .joinToString("\t") { clean(it.toString()) }
                )
                w.write("\n")
            }
        }
    }

    fun read(snap: String, input: InputStream): Info {
        var complete = false
        var date = ""
        var name = ""
        val entries = ArrayList<Entry>()
        input.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                if (line.isBlank()) continue
                val p = line.split('\t')
                if (line.startsWith("#")) {
                    when (p[0]) {
                        "#estado" -> complete = p.getOrNull(1) == "COMPLETO"
                        "#fecha" -> date = p.getOrNull(1).orEmpty()
                        "#nombre" -> name = p.getOrNull(1).orEmpty()
                    }
                    continue
                }
                if (p.size < 7) continue
                val cat = runCatching { Category.valueOf(p[1]) }.getOrNull() ?: continue
                entries += Entry(
                    kind = p[0].firstOrNull() ?: continue,
                    category = cat,
                    origin = p[2],
                    snap = p[3],
                    usbRel = p[4],
                    size = p[5].toLongOrNull() ?: continue,
                    mtime = p[6].toLongOrNull() ?: 0L,
                    extra = p.getOrNull(7).orEmpty(),
                )
            }
        }
        return Info(snap, complete, date, name, entries)
    }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}

/** Estado compartido entre el servicio que copia y la pantalla. */
object JobState {
    enum class Kind { BACKUP, RESTORE }

    data class DeleteItem(val path: String, val size: Long, val mtime: Long, val usbPath: String)

    sealed interface Status {
        data object Idle : Status

        data class Running(
            val kind: Kind,
            val phase: String,
            val detail: String = "",
            val doneFiles: Int = 0,
            val totalFiles: Int = 0,
            val doneBytes: Long = 0,
            val totalBytes: Long = 0,
        ) : Status

        data class Finished(
            val kind: Kind,
            /** true solo si se copió TODO sin errores ni cancelación. */
            val ok: Boolean,
            val title: String,
            val message: String,
            val errors: List<String>,
            /** SystemClock.elapsedRealtime() del momento en que terminó. */
            val completedAt: Long,
            val snap: String = "",
            val deletable: List<DeleteItem> = emptyList(),
        ) : Status
    }

    val status = MutableStateFlow<Status>(Status.Idle)

    @Volatile var cancelRequested = false

    /** Para ofrecer el borrado una sola vez por respaldo. */
    @Volatile var deletePromptHandled = false
}

object Prefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("respaldo", Context.MODE_PRIVATE)

    fun treeUri(ctx: Context): Uri? = prefs(ctx).getString("tree", null)?.let(Uri::parse)

    fun setTreeUri(ctx: Context, uri: Uri) = prefs(ctx).edit().putString("tree", uri.toString()).apply()

    /** La USB autorizada, o null si nunca se autorizó o Android ya retiró el permiso. */
    fun usb(ctx: Context): Usb? {
        val uri = treeUri(ctx) ?: return null
        val granted = ctx.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        return if (granted) Usb(ctx, uri) else null
    }

    fun releaseOthers(ctx: Context, keep: Uri) {
        for (p in ctx.contentResolver.persistedUriPermissions) {
            if (p.uri != keep) runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    p.uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
    }
}

fun fmtBytes(b: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = b.toDouble()
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024; i++
    }
    return if (i == 0) "$b B" else String.format(Locale.US, "%.1f %s", v, units[i])
}

/** Quita caracteres que no se permiten en nombres de archivo de la USB (FAT32/exFAT). */
fun safeName(s: String): String =
    s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.').take(80)
