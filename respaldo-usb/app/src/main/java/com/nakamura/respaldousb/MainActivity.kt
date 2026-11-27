package com.nakamura.respaldousb

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nakamura.respaldousb.JobState.Kind
import com.nakamura.respaldousb.JobState.Status
import com.nakamura.respaldousb.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var usbReady = false
    private var usbFs = UsbFs.UNKNOWN

    private val storage by lazy { getSystemService(StorageManager::class.java) }
    private val volumeCallback = object : StorageManager.StorageVolumeCallback() {
        override fun onStateChanged(volume: StorageVolume) = refresh()
    }

    private val pickUsb = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.data?.let(::onUsbPicked)
    }
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnPermFiles.setOnClickListener { openAllFilesSettings() }
        b.btnPermNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) askNotif.launch(POST_NOTIFICATIONS)
        }
        b.btnUsb.setOnClickListener { requestUsb() }
        b.btnFormat.setOnClickListener { explainFormat() }
        b.btnBackup.setOnClickListener { startBackup() }
        b.btnCancel.setOnClickListener {
            if (JobState.status.value is Status.Running) {
                JobState.cancelRequested = true
                b.tvPhase.text = "Cancelando…"
            } else {
                JobState.status.value = Status.Idle
            }
        }
        b.btnRestore.setOnClickListener { chooseSnapshot() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                JobState.status.collect(::render)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        storage.registerStorageVolumeCallback(mainExecutor, volumeCallback)
        refresh()
    }

    override fun onStop() {
        storage.unregisterStorageVolumeCallback(volumeCallback)
        super.onStop()
    }

    // ---------- Permisos y USB ----------

    private fun hasAllFiles() = Environment.isExternalStorageManager()

    private fun hasNotif() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openAllFilesSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun requestUsb() {
        val vol = Usb.connectedVolume(this)
        if (vol == null) {
            info("No veo la memoria", "Conecta la memoria USB con el adaptador OTG y espera unos segundos.\n\nSi el teléfono pregunta qué hacer con la USB, elige «Transferir archivos» o simplemente cierra el aviso.")
            return
        }
        info(
            "Autorizar la memoria",
            "Se abrirá el selector de Android en tu memoria USB.\n\nNo entres a ninguna carpeta: toca «Usar esta carpeta» y luego «Permitir».",
        ) { pickUsb.launch(vol.createOpenDocumentTreeIntent()) }
    }

    private fun onUsbPicked(uri: Uri) {
        val docId = DocumentsContract.getTreeDocumentId(uri)
        if (docId.startsWith("primary")) {
            info("Esa es la memoria del teléfono", "Elegiste la memoria interna. Vuelve a tocar «Autorizar USB» y elige la memoria USB.")
            return
        }
        contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        Prefs.setTreeUri(this, uri)
        Prefs.releaseOthers(this, uri)
        refresh()
    }

    private fun refresh() {
        val files = hasAllFiles()
        val notif = hasNotif()
        b.tvPerm.text = buildString {
            append(if (files) "✔ Acceso a todos los archivos" else "✖ Falta el acceso a todos los archivos (necesario para leer y liberar espacio)")
            append("\n")
            append(if (notif) "✔ Notificaciones (para ver el avance con la pantalla apagada)" else "• Notificaciones desactivadas (opcional)")
        }
        b.btnPermFiles.visibility = if (files) View.GONE else View.VISIBLE
        b.btnPermNotif.visibility = if (notif) View.GONE else View.VISIBLE

        lifecycleScope.launch {
            val vol = Usb.connectedVolume(this@MainActivity)
            val usb = Prefs.usb(this@MainActivity)
            val (ready, free) = withContext(Dispatchers.IO) {
                val ok = vol != null && usb != null && usb.volumeId.equals(vol.uuid, true) && usb.isAvailable()
                ok to if (ok) Usb.freeBytes(this@MainActivity, usb!!.volumeId) else null
            }
            usbReady = ready
            val name = vol?.getDescription(this@MainActivity) ?: ""
            val uuid = vol?.uuid
            usbFs = uuid?.let { Usb.fsType(it).first } ?: UsbFs.UNKNOWN
            val total = uuid?.let { Usb.totalBytes(this@MainActivity, it) }
            val fsLine = when (usbFs) {
                UsbFs.EXFAT -> "Formato: exFAT ✔ (acepta videos de cualquier tamaño)"
                UsbFs.FAT32 -> "Formato: FAT32 ⚠ Los videos de más de 4 GB no caben. Recomendado: formatear en exFAT."
                UsbFs.NTFS -> "Formato: NTFS ⚠ Muchos teléfonos solo pueden leerlo, no escribir. Recomendado: exFAT."
                UsbFs.OTHER -> "Formato: ${uuid?.let { Usb.fsType(it).second }} ⚠ Recomendado: exFAT."
                UsbFs.UNKNOWN -> when {
                    total == null -> "Formato: no se pudo saber."
                    total <= 34L * 1024 * 1024 * 1024 -> "Formato: no se pudo saber (por su tamaño, probablemente FAT32 ⚠)."
                    else -> "Formato: no se pudo saber (por su tamaño, probablemente exFAT)."
                }
            }
            b.tvUsb.text = when {
                vol == null -> "No se detecta ninguna memoria USB. Conéctala con el adaptador OTG."
                !ready -> "Memoria detectada: $name.\n$fsLine\nToca «Autorizar USB» para que la app pueda guardar en ella."
                else -> "✔ Lista: $name" + (total?.let { " (${fmtBytes(it)})" } ?: "") +
                    (free?.let { "\nEspacio libre: ${fmtBytes(it)}" } ?: "") + "\n$fsLine"
            }
            b.btnUsb.text = if (ready) "Volver a autorizar" else "Autorizar USB"
            b.btnUsb.visibility = if (vol == null && !ready) View.GONE else View.VISIBLE
            b.btnFormat.visibility = if (vol != null && usbFs != UsbFs.EXFAT) View.VISIBLE else View.GONE
            updateButtons()
        }
    }

    private fun updateButtons() {
        val busy = JobState.status.value is Status.Running
        b.btnBackup.isEnabled = hasAllFiles() && usbReady && !busy
        b.btnRestore.isEnabled = hasAllFiles() && usbReady && !busy
    }

    // ---------- Respaldo ----------

    private fun startBackup() {
        val cats = buildSet {
            if (b.cbImagenes.isChecked) add(Category.IMAGENES)
            if (b.cbVideos.isChecked) add(Category.VIDEOS)
            if (b.cbAudio.isChecked) add(Category.AUDIO)
            if (b.cbDocumentos.isChecked) add(Category.DOCUMENTOS)
            if (b.cbApks.isChecked) add(Category.APKS)
        }
        if (cats.isEmpty()) {
            Toast.makeText(this, "Elige al menos una categoría", Toast.LENGTH_SHORT).show()
            return
        }
        val go = { BackupService.backup(this, cats, b.etName.text?.toString().orEmpty(), b.cbSkip.isChecked) }
        if (usbFs == UsbFs.FAT32 && (Category.VIDEOS in cats || Category.DOCUMENTOS in cats)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Tu USB está en FAT32")
                .setMessage(
                    "Los archivos de más de 4 GB (videos largos o en 4K) no se pueden guardar en FAT32. " +
                        "Si hay alguno, la app te dirá cuáles quedaron fuera y NO ofrecerá borrar nada del teléfono.\n\n" +
                        "Para que quepa todo, formatea la USB en exFAT antes de respaldar.",
                )
                .setNegativeButton("Ver cómo formatear") { _, _ -> explainFormat() }
                .setPositiveButton("Respaldar así") { _, _ -> go() }
                .show()
        } else {
            go()
        }
    }

    // ---------- Formato de la USB ----------

    private fun explainFormat() {
        val vol = Usb.connectedVolume(this) ?: return
        lifecycleScope.launch {
            val backups = Prefs.usb(this@MainActivity)
                ?.takeIf { it.volumeId.equals(vol.uuid, true) }
                ?.let { withContext(Dispatchers.IO) { Snapshots.list(it).size } } ?: 0
            val total = vol.uuid?.let { Usb.totalBytes(this@MainActivity, it) }
            val small = total != null && total <= 34L * 1024 * 1024 * 1024
            val msg = buildString {
                append("⚠ FORMATEAR BORRA TODO lo que tenga la memoria USB.")
                if (backups > 0) append(" Esta USB ya tiene $backups respaldo(s): se perderían.")
                append(" Si tiene algo importante, cópialo antes a otro lado.\n\n")
                append("EN EL TELÉFONO: toca «Abrir ajustes», entra a la memoria USB y elige «Formatear».")
                if (small) {
                    append(" Ojo: tu memoria es de 32 GB o menos y Android la suele dejar en FAT32 aunque la formatees. Para esa usa la computadora.")
                } else {
                    append(" Android usa exFAT en memorias de más de 32 GB.")
                }
                append("\n\nEN UNA COMPUTADORA (siempre exFAT):\n")
                append("• Windows: clic derecho en la USB › Formatear › Sistema de archivos: exFAT › Iniciar.\n")
                append("• Mac: Utilidad de Discos › la USB › Borrar › Formato: ExFAT.\n\n")
                append("Después vuelve a conectarla y toca «Autorizar USB» otra vez.")
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Formatear en exFAT")
                .setMessage(msg)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Abrir ajustes") { _, _ -> openVolumeSettings(vol) }
                .show()
        }
    }

    /** Abre la pantalla de Android de esa USB (ahí está «Formatear»); si no existe, la de almacenamiento. */
    private fun openVolumeSettings(vol: StorageVolume) {
        val intents = buildList {
            vol.uuid?.let {
                add(
                    Intent("android.provider.action.DOCUMENT_ROOT_SETTINGS")
                        .setData(DocumentsContract.buildRootUri("com.android.externalstorage.documents", it)),
                )
            }
            add(Intent(Settings.ACTION_MEMORY_CARD_SETTINGS))
            add(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
            add(Intent(Settings.ACTION_SETTINGS))
        }
        for (i in intents) {
            try {
                startActivity(i)
                return
            } catch (e: Exception) {
                // probar la siguiente
            }
        }
    }

    private fun render(s: Status) {
        when (s) {
            Status.Idle -> b.cardProgress.visibility = View.GONE

            is Status.Running -> {
                b.cardProgress.visibility = View.VISIBLE
                b.tvPhase.text = if (JobState.cancelRequested) "Cancelando…" else s.phase
                b.progress.visibility = View.VISIBLE
                if (s.totalBytes > 0) {
                    b.progress.isIndeterminate = false
                    b.progress.setProgressCompat((s.doneBytes * 1000 / s.totalBytes).toInt(), true)
                    b.tvDetail.text = "${s.doneFiles} de ${s.totalFiles} archivos · " +
                        "${fmtBytes(s.doneBytes)} de ${fmtBytes(s.totalBytes)}\n${s.detail}"
                } else {
                    b.progress.isIndeterminate = true
                    b.tvDetail.text = if (s.totalFiles > 0) "${s.doneFiles} de ${s.totalFiles}\n${s.detail}" else s.detail
                }
                b.btnCancel.text = "Cancelar"
                b.btnCancel.visibility = View.VISIBLE
            }

            is Status.Finished -> {
                b.cardProgress.visibility = View.VISIBLE
                b.tvPhase.text = s.title
                b.progress.visibility = View.GONE
                b.btnCancel.text = "Ocultar"
                var text = s.message
                if (s.errors.isNotEmpty()) {
                    text += "\nDetalles:\n" + s.errors.take(20).joinToString("\n") { "• $it" }
                    if (s.errors.size > 20) text += "\n… y ${s.errors.size - 20} más"
                }
                b.tvDetail.text = text

                // Ofrecer liberar espacio: SOLO si el respaldo quedó completo y terminó hace 10 s o menos.
                if (s.kind == Kind.BACKUP && !JobState.deletePromptHandled) {
                    JobState.deletePromptHandled = true
                    val age = SystemClock.elapsedRealtime() - s.completedAt
                    if (s.ok && s.deletable.isNotEmpty()) {
                        if (age <= 10_000) {
                            askDelete(s)
                        } else {
                            b.tvDetail.append("\n(La opción de liberar espacio solo aparece justo al terminar, con la app abierta.)")
                        }
                    }
                }
            }
        }
        updateButtons()
    }

    // ---------- Liberar espacio ----------

    private fun askDelete(s: Status.Finished) {
        val total = s.deletable.sumOf { it.size }
        MaterialAlertDialogBuilder(this)
            .setTitle("¿Liberar espacio en el teléfono?")
            .setMessage(
                "El respaldo terminó COMPLETO y cada archivo se verificó en la USB.\n\n" +
                    "¿Borrar del teléfono los ${s.deletable.size} archivos respaldados (${fmtBytes(total)})?\n\n" +
                    "Quedan guardados en la USB en:\n$BASE_DIR/${s.snap}\n\n" +
                    "Las apps instaladas NO se borran. Esto no se puede deshacer.",
            )
            .setCancelable(false)
            .setNegativeButton("No, conservar", null)
            .setPositiveButton("Borrar del teléfono") { _, _ -> deleteFiles(s.deletable) }
            .show()
    }

    private fun deleteFiles(items: List<JobState.DeleteItem>) {
        val usb = Prefs.usb(this) ?: return
        b.btnCancel.visibility = View.GONE
        b.tvPhase.text = "Liberando espacio…"
        b.progress.visibility = View.VISIBLE
        b.progress.isIndeterminate = true
        lifecycleScope.launch {
            var deleted = 0
            var freed = 0L
            var kept = 0
            withContext(Dispatchers.IO) {
                val paths = ArrayList<String>()
                for (it in items) {
                    val f = File(it.path)
                    if (!f.exists()) continue
                    // Solo si el archivo sigue igual en el teléfono Y su copia está en la USB con el mismo tamaño.
                    val same = f.length() == it.size && f.lastModified() / 1000 == it.mtime / 1000
                    if (!same || usb.stat(it.usbPath)?.size != it.size) {
                        kept++
                        continue
                    }
                    if (f.delete()) {
                        deleted++
                        freed += it.size
                        paths += it.path
                    } else {
                        kept++
                    }
                }
                paths.chunked(300).forEach {
                    MediaScannerConnection.scanFile(this@MainActivity, it.toTypedArray(), null, null)
                }
            }
            b.progress.visibility = View.GONE
            b.btnCancel.visibility = View.VISIBLE
            b.tvPhase.text = "Espacio liberado ✔"
            b.tvDetail.text = "Se borraron $deleted archivos del teléfono y liberaste ${fmtBytes(freed)}." +
                (if (kept > 0) "\n$kept archivos se dejaron en el teléfono porque cambiaron o no se pudo confirmar su copia." else "")
            refresh()
        }
    }

    // ---------- Restaurar ----------

    private fun chooseSnapshot() {
        val usb = Prefs.usb(this) ?: return
        lifecycleScope.launch {
            val infos = withContext(Dispatchers.IO) { Snapshots.list(usb) }
            if (infos.isEmpty()) {
                info("Sin respaldos", "No encontré respaldos en esta memoria USB (carpeta $BASE_DIR).")
                return@launch
            }
            val newestFirst = infos.reversed()
            val labels = listOf("TODOS los respaldos\n(lo más reciente de cada archivo)") + newestFirst.map(Snapshots::describe)
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("¿Qué respaldo quieres restaurar?")
                .setItems(labels.toTypedArray()) { _, which ->
                    val snap = if (which == 0) null else newestFirst[which - 1].snap
                    chooseWhatToRestore(usb, snap, Snapshots.select(infos, snap))
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    private fun chooseWhatToRestore(usb: Usb, snap: String?, entries: List<Entry>) {
        val files = entries.filter { it.kind == 'F' }
        val apps = entries.filter { it.kind == 'A' }.groupBy { it.pkg }
        val options = ArrayList<String>()
        if (files.isNotEmpty()) options += "Archivos: ${files.size} (${fmtBytes(files.sumOf { it.size })})"
        if (apps.isNotEmpty()) options += "Reinstalar apps: ${apps.size}"
        if (options.isEmpty()) {
            info("Respaldo vacío", "Ese respaldo no tiene archivos.")
            return
        }
        val checked = BooleanArray(options.size) { true }
        MaterialAlertDialogBuilder(this)
            .setTitle("¿Qué quieres restaurar?")
            .setMultiChoiceItems(options.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Restaurar") { _, _ ->
                val wantFiles = files.isNotEmpty() && checked[0]
                val wantApps = apps.isNotEmpty() && checked[options.lastIndex]
                if (wantFiles) BackupService.restore(this, snap)
                if (wantApps) chooseApps(usb, apps)
            }
            .show()
    }

    private fun isInstalled(pkg: String) = runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun chooseApps(usb: Usb, apps: Map<String, List<Entry>>) {
        val list = apps.entries.sortedBy { it.value.first().extra.lowercase() }
        val labels = list.map { (pkg, parts) ->
            val name = parts.first().extra.ifEmpty { pkg }
            if (isInstalled(pkg)) "$name (ya instalada)" else name
        }
        val checked = BooleanArray(list.size) { !isInstalled(list[it].key) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Apps a reinstalar")
            .setMultiChoiceItems(labels.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Instalar") { _, _ ->
                installApps(usb, list.filterIndexed { i, _ -> checked[i] }.map { it.value })
            }
            .show()
    }

    private fun installApps(usb: Usb, apps: List<List<Entry>>) {
        if (apps.isEmpty()) return
        if (!packageManager.canRequestPackageInstalls()) {
            info(
                "Falta un permiso",
                "Android necesita que permitas a Respaldo USB instalar apps.\n\nActiva «Permitir de esta fuente», regresa y vuelve a tocar «Ver respaldos en la USB».",
            ) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            return
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Instalando apps")
            .setMessage("Preparando…")
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val installer = AppInstaller(this@MainActivity, usb)
            val failed = ArrayList<String>()
            var ok = 0
            apps.forEachIndexed { i, parts ->
                val name = parts.first().extra.ifEmpty { parts.first().pkg }
                dialog.setMessage("(${i + 1} de ${apps.size}) $name\n\nAcepta la ventana de instalación de Android.")
                val err = installer.install(parts)
                if (err == null) ok++ else failed += "$name: $err"
            }
            dialog.dismiss()
            info(
                "Apps",
                "Instaladas: $ok" + if (failed.isEmpty()) "" else "\nNo instaladas:\n" + failed.joinToString("\n") { "• $it" },
            )
        }
    }

    private fun info(title: String, msg: String, onOk: (() -> Unit)? = null): AlertDialog =
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("Entendido") { _, _ -> onOk?.invoke() }
            .show()
}
