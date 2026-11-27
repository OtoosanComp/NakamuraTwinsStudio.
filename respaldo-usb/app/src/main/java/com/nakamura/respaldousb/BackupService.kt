package com.nakamura.respaldousb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nakamura.respaldousb.JobState.Kind
import com.nakamura.respaldousb.JobState.Status.Finished
import com.nakamura.respaldousb.JobState.Status.Running
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Copia en segundo plano para que siga aunque se apague la pantalla. */
class BackupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotif = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> JobState.cancelRequested = true
            ACTION_BACKUP, ACTION_RESTORE -> if (job == null) {
                start(intent)
            } else {
                // Ya hay una copia en curso: Android exige volver a llamar startForeground.
                val r = JobState.status.value as? Running ?: Running(Kind.BACKUP, "Copiando…")
                startForeground(NOTIF_PROGRESS, progressNotif(r), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
            else -> if (job == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        createChannels()
        val kind = if (intent.action == ACTION_BACKUP) Kind.BACKUP else Kind.RESTORE
        startForeground(
            NOTIF_PROGRESS,
            progressNotif(Running(kind, "Preparando…")),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RespaldoUSB:copia")
            .apply { acquire(6 * 60 * 60 * 1000L) }

        JobState.cancelRequested = false
        JobState.deletePromptHandled = false
        JobState.status.value = Running(kind, "Preparando…")

        job = scope.launch {
            val result = try {
                val usb = Prefs.usb(this@BackupService) ?: error("No hay una memoria USB autorizada.")
                if (!usb.isAvailable()) error("La memoria USB no está conectada.")
                if (kind == Kind.BACKUP) {
                    val cats = intent.getStringArrayExtra(EXTRA_CATS).orEmpty()
                        .mapNotNull { runCatching { Category.valueOf(it) }.getOrNull() }.toSet()
                    BackupEngine(this@BackupService, usb).run(
                        BackupEngine.Params(
                            cats,
                            intent.getStringExtra(EXTRA_NAME).orEmpty(),
                            intent.getBooleanExtra(EXTRA_SKIP, true),
                        ),
                        ::onProgress,
                    )
                } else {
                    RestoreEngine(this@BackupService, usb).run(intent.getStringExtra(EXTRA_SNAP), ::onProgress)
                }
            } catch (e: Throwable) {
                Finished(kind, false, "Error", e.message ?: e.toString(), emptyList(), SystemClock.elapsedRealtime())
            }
            JobState.status.value = result
            finish(result)
        }
    }

    private fun onProgress(r: Running) {
        JobState.status.value = r
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotif >= 1000) {
            lastNotif = now
            getSystemService(NotificationManager::class.java).notify(NOTIF_PROGRESS, progressNotif(r))
        }
    }

    private fun finish(r: Finished) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            NOTIF_DONE,
            NotificationCompat.Builder(this, CH_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(r.title)
                .setContentText(r.message.lineSequence().firstOrNull { it.isNotBlank() })
                .setStyle(NotificationCompat.BigTextStyle().bigText(r.message))
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build(),
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        wakeLock?.takeIf { it.isHeld }?.release()
        job = null
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 limita los servicios de sincronización a 6 h: se cancela con orden.
        JobState.cancelRequested = true
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotif(r: Running): Notification {
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, BackupService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(r.phase)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(0, "Cancelar", cancel)
        if (r.totalBytes > 0) {
            b.setProgress(1000, (r.doneBytes * 1000 / r.totalBytes).toInt(), false)
            b.setContentText("${r.doneFiles}/${r.totalFiles} · ${fmtBytes(r.doneBytes)} de ${fmtBytes(r.totalBytes)}")
        } else {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Progreso", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Resultado", NotificationManager.IMPORTANCE_DEFAULT))
    }

    companion object {
        const val ACTION_BACKUP = "respaldo.BACKUP"
        const val ACTION_RESTORE = "respaldo.RESTORE"
        const val ACTION_CANCEL = "respaldo.CANCEL"
        const val EXTRA_CATS = "cats"
        const val EXTRA_NAME = "name"
        const val EXTRA_SKIP = "skip"
        const val EXTRA_SNAP = "snap"
        private const val CH_PROGRESS = "progreso"
        private const val CH_DONE = "resultado"
        private const val NOTIF_PROGRESS = 1
        private const val NOTIF_DONE = 2

        fun backup(ctx: Context, cats: Set<Category>, name: String, skip: Boolean) =
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, BackupService::class.java).setAction(ACTION_BACKUP)
                    .putExtra(EXTRA_CATS, cats.map { it.name }.toTypedArray())
                    .putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_SKIP, skip),
            )

        fun restore(ctx: Context, snap: String?) =
            ContextCompat.startForegroundService(
                ctx,
                Intent(ctx, BackupService::class.java).setAction(ACTION_RESTORE).putExtra(EXTRA_SNAP, snap),
            )
    }
}
