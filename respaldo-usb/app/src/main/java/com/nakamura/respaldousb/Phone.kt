package com.nakamura.respaldousb

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Environment
import java.io.File

object Phone {
    val root: File get() = Environment.getExternalStorageDirectory()

    /** Carpetas que Android no deja leer o que no vale la pena copiar. */
    private val SKIP = setOf("Android/data", "Android/obb")

    data class PhoneFile(val file: File, val rel: String, val category: Category)

    /** Recorre el almacenamiento interno y clasifica cada archivo por tipo. */
    fun scan(cats: Set<Category>, cancelled: () -> Boolean): List<PhoneFile> {
        val rootPath = root.absolutePath
        val out = ArrayList<PhoneFile>()
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty() && !cancelled()) {
            val dir = stack.removeLast()
            val rel = dir.absolutePath.removePrefix(rootPath).trimStart('/')
            if (rel in SKIP) continue
            val children = dir.listFiles() ?: continue
            for (f in children) {
                // Carpetas/archivos ocultos: miniaturas, papelera, cachés...
                if (f.name.startsWith(".")) continue
                if (f.isDirectory) {
                    stack.add(f)
                } else {
                    val cat = Category.forFile(f.name) ?: continue
                    if (cat in cats) out += PhoneFile(f, if (rel.isEmpty()) f.name else "$rel/${f.name}", cat)
                }
            }
        }
        return out
    }

    data class App(val pkg: String, val label: String, val version: String, val parts: List<File>)

    /** Apps que instalaste tú (no las del sistema), con todos sus archivos APK. */
    @Suppress("DEPRECATION")
    fun installedApps(ctx: Context): List<App> {
        val pm = ctx.packageManager
        return pm.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != ctx.packageName }
            .mapNotNull { ai ->
                val base = File(ai.sourceDir ?: return@mapNotNull null)
                if (!base.canRead()) return@mapNotNull null
                val splits = ai.splitSourceDirs.orEmpty().map(::File)
                val version = runCatching { pm.getPackageInfo(ai.packageName, 0).versionName }.getOrNull().orEmpty()
                App(ai.packageName, pm.getApplicationLabel(ai).toString(), version, listOf(base) + splits)
            }
            .sortedBy { it.label.lowercase() }
    }
}
