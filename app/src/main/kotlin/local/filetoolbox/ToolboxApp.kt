package local.filetoolbox

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.annotation.OptIn
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import local.filetoolbox.core.AppSettings
import local.filetoolbox.core.JobRunner
import local.filetoolbox.core.JobService
import local.filetoolbox.core.OutputStore

class ToolboxApp : Application() {
    lateinit var settings: AppSettings
        private set
    lateinit var runner: JobRunner
        private set

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        settings = AppSettings(this)
        runner = JobRunner(this, OutputStore(this, settings))

        runner.workDir.deleteRecursively()

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(JobService.CHANNEL, "Progress", NotificationManager.IMPORTANCE_LOW)
        )
    }
}
