package com.nakamura.respaldousb

import android.content.Context
import android.media.MediaScannerConnection
import android.os.StatFs
import android.os.SystemClock
import com.nakamura.respaldousb.JobState.Kind
import com.nakamura.respaldousb.JobState.Status.Finished
import com.nakamura.respaldousb.JobState.Status.Running
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

object Snapshots {
    /** Todos los respaldos de la USB que tienen índice, del más viejo al más nuevo. */
    fun list(usb: Usb): List<Manifest.Info> =
        usb.list(BASE_DIR).filter { it.isDir }.mapNotNull { d ->
            runCatching { usb.openIn("$BASE_DIR/${d.name}/${Manifest.FILE}").use { Manifest.read(d.name, it) } }
                .getOrNull()
        }.sortedBy { it.snap }

    /** Lo que hay que restaurar: un respaldo, o todos (snap = null) quedándose con lo más reciente. */
    fun select(all: List<Manifest.Info>, snap: String?): List<Entry> {
        if (snap != null) return all.firstOrNull { it.snap == snap }?.entries.orEmpty()
        val files = LinkedHashMap<String, Entry>()
        val apps = LinkedHashMap<String, List<Entry>>()
        for (info in all) {
            for (e in info.entries) if (e.kind == 'F') files[e.origin] = e
            info.entries.filter { it.kind == 'A' }.groupBy { it.pkg }.forEach { (pkg, parts) -> apps[pkg] = parts }
        }
        return files.values + apps.values.flatten()
    }

    fun describe(info: Manifest.Info): String {
        val files = info.entries.filter { it.kind == 'F' }
        val apps = info.entries.filter { it.kind == 'A' }.map { it.pkg }.distinct().size
        return buildString {
            append(info.date.ifEmpty { info.snap })
            if (info.name.isNotEmpty()) append(" · ${info.name}")
            append("\n${files.size} archivos (${fmtBytes(files.sumOf { it.size })})")
            if (apps > 0) append(" · $apps apps")
            if (!info.complete) append(" · INCOMPLETO")
        }
    }
}

/** Regresa los archivos de la USB a su carpeta original en el teléfono. */
class RestoreEngine(private val ctx: Context, private val usb: Usb) {

    fun run(snap: String?, report: (Running) -> Unit): Finished {
        val k = Kind.RESTORE
        report(Running(k, "Leyendo respaldos de la USB…"))
        val infos = Snapshots.list(usb)
        if (infos.isEmpty()) {
            return Finished(k, false, "No hay respaldos", "No se encontraron respaldos en esta USB.", emptyList(), SystemClock.elapsedRealtime())
        }
        val entries = Snapshots.select(infos, snap).filter { it.kind == 'F' && isSafe(it.origin) }

        val pending = entries.filter { e ->
            val f = File(Phone.root, e.origin)
            !(f.exists() && f.length() == e.size)
        }
        val already = entries.size - pending.size
        val need = pending.sumOf { it.size }
        val free = runCatching { StatFs(Phone.root.path).availableBytes }.getOrNull()
        if (free != null && need > free) {
            return Finished(
                k, false, "No hay espacio en el teléfono",
                "Hay que copiar ${fmtBytes(need)} y el teléfono tiene ${fmtBytes(free)} libres.",
                emptyList(), SystemClock.elapsedRealtime(),
            )
        }

        val buf = ByteArray(1 shl 20)
        val restored = ArrayList<String>()
        val errors = ArrayList<String>()
        var doneBytes = 0L
        var doneFiles = 0
        var last = 0L
        fun tick(detail: String) {
            val t = SystemClock.elapsedRealtime()
            if (t - last < 300) return
            last = t
            report(Running(k, "Restaurando al teléfono…", detail, doneFiles, pending.size, doneBytes, need))
        }
        for (e in pending) {
            if (JobState.cancelRequested) break
            tick(e.origin)
            val wanted = File(Phone.root, e.origin)
            val dest = if (wanted.exists()) uniqueName(wanted) else wanted
            val tmp = File(dest.parentFile, ".${dest.name}.parcial")
            try {
                dest.parentFile?.mkdirs()
                usb.openIn(e.usbPath).use { input ->
                    FileOutputStream(tmp).use { out ->
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                            doneBytes += r
                            tick(e.origin)
                            if (JobState.cancelRequested) throw IOException("cancelado")
                        }
                    }
                }
                if (tmp.length() != e.size) throw IOException("el archivo copiado no coincide")
                if (!tmp.renameTo(dest)) throw IOException("no se pudo guardar")
                if (e.mtime > 0) dest.setLastModified(e.mtime)
                restored += dest.absolutePath
            } catch (ex: Exception) {
                tmp.delete()
                if (!JobState.cancelRequested && !usb.isAvailable()) {
                    errors += "Se desconectó la memoria USB a mitad de la restauración."
                    break
                }
                if (!JobState.cancelRequested) errors += "${e.origin}: ${ex.message ?: ex.javaClass.simpleName}"
            }
            doneFiles++
        }

        // Que la galería y los reproductores vean los archivos
        restored.chunked(300).forEach {
            MediaScannerConnection.scanFile(ctx, it.toTypedArray(), null, null)
        }

        val cancelled = JobState.cancelRequested
        val ok = !cancelled && errors.isEmpty()
        val msg = buildString {
            append("Restaurados: ${restored.size} archivos (${fmtBytes(doneBytes)})\n")
            if (already > 0) append("Ya estaban en el teléfono: $already\n")
            if (errors.isNotEmpty()) append("Con error: ${errors.size}\n")
            if (cancelled) append("\nSe canceló antes de terminar.\n")
        }
        val title = when {
            ok -> "Restauración completa ✔"
            cancelled -> "Restauración cancelada"
            else -> "Restauración con errores"
        }
        return Finished(k, ok, title, msg, errors, SystemClock.elapsedRealtime(), snap.orEmpty())
    }

    /** Evita rutas raras en el índice (ej. "../") y carpetas privadas de otras apps. */
    private fun isSafe(origin: String) =
        origin.isNotEmpty() && !origin.startsWith("/") && origin.split('/').none { it == ".." || it.isEmpty() } &&
            !origin.startsWith("Android/data/") && !origin.startsWith("Android/obb/")

    private fun uniqueName(f: File): File {
        val base = f.nameWithoutExtension
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (true) {
            val c = File(f.parentFile, if (i == 1) "$base (restaurado)$ext" else "$base (restaurado $i)$ext")
            if (!c.exists()) return c
            i++
        }
    }
}
