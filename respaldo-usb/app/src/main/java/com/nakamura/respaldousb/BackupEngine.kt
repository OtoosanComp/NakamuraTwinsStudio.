package com.nakamura.respaldousb

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.nakamura.respaldousb.JobState.Kind
import com.nakamura.respaldousb.JobState.Status.Finished
import com.nakamura.respaldousb.JobState.Status.Running
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crea un "punto de respaldo": RespaldosTelefono/2026-11-27_15-30_Viaje/
 *   Imagenes/<ruta original>   Videos/...   Audio/...   Documentos/...
 *   APKs/Apps/<App (paquete)>/base.apk ...   APKs/Archivos/<ruta original>
 *   respaldo.tsv  ← índice con la ruta original de cada archivo (para restaurar)
 */
class BackupEngine(private val ctx: Context, private val usb: Usb) {

    data class Params(val cats: Set<Category>, val name: String, val skipExisting: Boolean)

    private class Job(
        val src: File,
        val kind: Char,
        val category: Category,
        val origin: String,
        val dir: String,
        val fileName: String,
        val size: Long,
        val mtime: Long,
        val extra: String,
    ) {
        val key get() = "$kind|$origin|$size|${mtime / 1000}"
    }

    private class Cancelled : Exception()

    private val cancelled get() = JobState.cancelRequested

    fun run(p: Params, report: (Running) -> Unit): Finished {
        val k = Kind.BACKUP
        fun fail(title: String, msg: String) =
            Finished(k, false, title, msg, emptyList(), SystemClock.elapsedRealtime())

        // 1. Qué hay en el teléfono
        report(Running(k, "Buscando archivos en el teléfono…"))
        val jobs = ArrayList<Job>()
        for (pf in Phone.scan(p.cats) { cancelled }) {
            val parent = pf.rel.substringBeforeLast('/', "")
            val top = if (pf.category == Category.APKS) "APKs/Archivos" else pf.category.folder
            jobs += Job(
                pf.file, 'F', pf.category, pf.rel,
                if (parent.isEmpty()) top else "$top/$parent",
                pf.file.name, pf.file.length(), pf.file.lastModified(), "",
            )
        }
        if (Category.APKS in p.cats && !cancelled) {
            report(Running(k, "Revisando apps instaladas…"))
            for (app in Phone.installedApps(ctx)) {
                val dir = "APKs/Apps/" + safeName("${app.label} (${app.pkg})")
                val label = "${app.label} ${app.version}".trim()
                for (part in app.parts) {
                    jobs += Job(
                        part, 'A', Category.APKS, "${app.pkg}/${part.name}", dir,
                        part.name, part.length(), part.lastModified(), label,
                    )
                }
            }
        }
        if (cancelled) return fail("Respaldo cancelado", "No se copió nada.")
        if (jobs.isEmpty()) return fail("No hay nada que respaldar", "No se encontraron archivos de los tipos elegidos.")

        // 2. Lo que ya está en respaldos anteriores (se comprueba que la copia siga en la USB)
        val previous = HashMap<String, Entry>()
        if (p.skipExisting) {
            report(Running(k, "Revisando respaldos anteriores en la USB…"))
            for (info in Snapshots.list(usb)) for (e in info.entries) previous[e.key] = e
        }
        val toCopy = ArrayList<Job>()
        val reused = ArrayList<Entry>()
        var last = 0L
        jobs.forEachIndexed { i, job ->
            if (cancelled) return fail("Respaldo cancelado", "No se copió nada.")
            val prev = previous[job.key]
            if (prev != null && usb.stat(prev.usbPath)?.size == job.size) reused += prev else toCopy += job
            val now = SystemClock.elapsedRealtime()
            if (prev != null && now - last > 300) {
                last = now
                report(Running(k, "Revisando respaldos anteriores en la USB…", job.origin, i, jobs.size))
            }
        }

        // 2b. FAT32 no acepta archivos de 4 GB o más: se avisan en vez de fallar a la mitad.
        val tooBig = ArrayList<String>()
        if (Usb.fsType(usb.volumeId).first == UsbFs.FAT32) {
            toCopy.removeAll { job ->
                (job.size > Usb.FAT32_MAX).also {
                    if (it) tooBig += "${job.origin}: pesa ${fmtBytes(job.size)} y la USB está en FAT32 " +
                        "(máximo 4 GB por archivo). Formatéala en exFAT para poder copiarlo."
                }
            }
        }

        // 3. ¿Cabe?
        val need = toCopy.sumOf { it.size }
        val free = Usb.freeBytes(ctx, usb.volumeId)
        if (free != null && need > free) {
            return fail(
                "No hay espacio suficiente en la USB",
                "Hay que copiar ${fmtBytes(need)} y la USB solo tiene ${fmtBytes(free)} libres.\n" +
                    "Quita alguna categoría o usa una memoria más grande.",
            )
        }

        // 4. Carpeta del respaldo con fecha (y nombre opcional, ej. "Viaje")
        val now = Date()
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(now)
        val label = safeName(p.name)
        val baseSnap = if (label.isEmpty()) stamp else "${stamp}_$label"
        var snap = baseSnap
        var n = 2
        while (usb.stat("$BASE_DIR/$snap") != null) snap = "${baseSnap}_${n++}"
        val snapRel = "$BASE_DIR/$snap"
        usb.mkdirs(snapRel)

        // 5. Copiar y verificar cada archivo
        val buf = ByteArray(1 shl 20)
        val copied = ArrayList<Entry>()
        val errors = ArrayList<String>(tooBig)
        var doneBytes = 0L
        var doneFiles = 0
        last = 0L
        fun tick(detail: String) {
            val t = SystemClock.elapsedRealtime()
            if (t - last < 300) return
            last = t
            report(Running(k, "Copiando a la USB…", detail, doneFiles, toCopy.size, doneBytes, need))
        }
        for (job in toCopy) {
            if (cancelled) break
            tick(job.origin)
            var uri: Uri? = null
            try {
                val (u, rel) = usb.createFile("$snapRel/${job.dir}", job.fileName)
                uri = u
                var written = 0L
                FileInputStream(job.src).use { input ->
                    usb.openOut(u).use { out ->
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                            written += r
                            doneBytes += r
                            tick(job.origin)
                            if (cancelled) throw Cancelled()
                        }
                    }
                }
                val st = usb.stat(rel)
                if (st == null || st.size != written) throw IOException("la copia en la USB no coincide")
                copied += Entry(
                    job.kind, job.category, job.origin, snap,
                    rel.removePrefix("$snapRel/"), written, job.mtime, job.extra,
                )
            } catch (e: Cancelled) {
                uri?.let(usb::delete)
                break
            } catch (e: Exception) {
                uri?.let(usb::delete)
                if (!usb.isAvailable()) {
                    errors += "Se desconectó la memoria USB a mitad del respaldo."
                    break
                }
                errors += "${job.origin}: ${e.message ?: e.javaClass.simpleName}"
            }
            doneFiles++
        }

        // 6. Índice del respaldo
        val wasCancelled = cancelled
        val all = reused + copied
        var complete = !wasCancelled && errors.isEmpty()
        report(Running(k, "Guardando índice del respaldo…", "", doneFiles, toCopy.size, doneBytes, need))
        try {
            val (mu, mrel) = usb.createFile(snapRel, Manifest.FILE)
            usb.openOut(mu).use {
                Manifest.write(
                    it,
                    Manifest.Info(
                        snap, complete,
                        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US).format(now),
                        p.name.trim(), all,
                    ),
                )
            }
            if (usb.stat(mrel) == null) throw IOException("no se encontró después de escribirlo")
        } catch (e: Exception) {
            errors += "No se pudo guardar el índice del respaldo: ${e.message}"
            complete = false
        }

        // 7. Resultado
        val perCat = all.filter { it.kind == 'F' }.groupingBy { it.category }.eachCount()
        val apps = all.filter { it.kind == 'A' }.map { it.pkg }.distinct().size
        val summary = buildString {
            append("Carpeta en la USB: $BASE_DIR/$snap\n\n")
            for (c in Category.entries) perCat[c]?.let { append("${c.folder}: $it\n") }
            if (apps > 0) append("Apps instaladas: $apps\n")
            append("\nCopiados ahora: ${copied.size} (${fmtBytes(copied.sumOf { it.size })})\n")
            if (reused.isNotEmpty()) append("Ya estaban en respaldos anteriores: ${reused.size}\n")
            if (errors.isNotEmpty()) append("No se pudieron copiar: ${errors.size}\n")
            if (wasCancelled) append("\nSe canceló antes de terminar.\n")
        }
        val title = when {
            complete -> "Respaldo completo ✔"
            wasCancelled -> "Respaldo cancelado"
            else -> "Respaldo terminado con errores"
        }
        val deletable = if (complete) {
            all.filter { it.kind == 'F' }.map {
                JobState.DeleteItem(File(Phone.root, it.origin).absolutePath, it.size, it.mtime, it.usbPath)
            }
        } else {
            emptyList()
        }
        return Finished(k, complete, title, summary, errors, SystemClock.elapsedRealtime(), snap, deletable)
    }
}
