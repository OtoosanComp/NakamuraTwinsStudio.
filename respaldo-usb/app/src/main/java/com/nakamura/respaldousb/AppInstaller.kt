package com.nakamura.respaldousb

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reinstala una app desde sus APK guardados en la USB (incluye apps divididas en varias partes). */
class AppInstaller(private val activity: Activity, private val usb: Usb) {

    /** Devuelve null si se instaló, o el motivo del fallo. */
    suspend fun install(parts: List<Entry>): String? {
        val action = "${activity.packageName}.INSTALL_RESULT"
        val result = CompletableDeferred<String?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        // Android muestra su ventana de "¿Instalar esta app?"
                        IntentCompat.getParcelableExtra(i, Intent.EXTRA_INTENT, Intent::class.java)?.let {
                            activity.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> result.complete(null)
                    else -> result.complete(
                        i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                            ?: if (status == PackageInstaller.STATUS_FAILURE_ABORTED) "cancelada" else "error $status"
                    )
                }
            }
        }
        ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            withContext(Dispatchers.IO) {
                val installer = activity.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(parts.first().pkg)
                val id = installer.createSession(params)
                try {
                    installer.openSession(id).use { session ->
                        for (part in parts) {
                            usb.openIn(part.usbPath).use { input ->
                                session.openWrite(part.origin.substringAfter('/'), 0, part.size).use { out ->
                                    input.copyTo(out, 1 shl 20)
                                    session.fsync(out)
                                }
                            }
                        }
                        val pi = PendingIntent.getBroadcast(
                            activity, id,
                            Intent(action).setPackage(activity.packageName),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                        )
                        session.commit(pi.intentSender)
                    }
                } catch (e: Exception) {
                    runCatching { installer.abandonSession(id) }
                    throw e
                }
            }
            return result.await()
        } catch (e: Exception) {
            return e.message ?: e.javaClass.simpleName
        } finally {
            activity.unregisterReceiver(receiver)
        }
    }
}
