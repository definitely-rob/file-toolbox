package local.filetoolbox.core

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.IBinder
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import local.filetoolbox.MainActivity
import local.filetoolbox.R
import local.filetoolbox.ToolboxApp

class JobService : Service() {
    private val scope = MainScope()
    private var watcher: Job? = null
    private val runner get() = (application as ToolboxApp).runner

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(
                NOTIFICATION_ID,
                notificationFor(runner.job.value),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: IllegalStateException) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CANCEL) runner.cancel()

        watcher?.cancel()
        watcher = scope.launch {
            runner.job.collect { job ->
                if (job == null || !job.isRunning) {
                    stopSelf(startId)
                } else {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notificationFor(job))
                    delay(500)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        runner.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notificationFor(job: ToolJob?): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, JobService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_toolbox)
            .setContentTitle(job?.title ?: getString(R.string.app_name))
            .setContentText(job?.stepLabel.orEmpty())
            .setProgress(100, ((job?.progress ?: 0f) * 100).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(null as Icon?, "Cancel", cancel).build())
            .build()
    }

    companion object {
        const val CHANNEL = "jobs"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_CANCEL = "local.filetoolbox.CANCEL"
        private const val URIS_PER_START = 500

        fun start(context: Context, inputs: List<Uri>) {
            val groups = if (inputs.isEmpty()) listOf(emptyList<Uri>()) else inputs.chunked(URIS_PER_START)
            for (group in groups) {
                val plain = Intent(context, JobService::class.java)
                val withFiles = Intent(plain).apply {
                    clipData = clipOf(group)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    context.startForegroundService(withFiles)
                } catch (e: SecurityException) {
                    context.startForegroundService(plain)
                } catch (e: IllegalStateException) {
                }
            }
        }
    }
}
