package hypnagogia.conflux.mouseprobe

import android.app.Application
import android.os.Build

class ProbeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        RemoteLog.init(this)
        InputLink.start()
        VideoLink.start()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            RemoteLog.recordCrash(thread, error)
            previousHandler?.uncaughtException(thread, error)
        }

        val version = packageManager.getPackageInfo(packageName, 0).versionName
        RemoteLog.log(
            "SESSION",
            "start app=$version manufacturer=\"${Build.MANUFACTURER}\" model=\"${Build.MODEL}\" " +
                "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}",
        )

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LOG_ENABLED, false)) {
            RemoteLog.parseEndpoint(prefs.getString(KEY_LOG_TARGET, "").orEmpty())?.let {
                RemoteLog.connect(it)
                InputLink.connect(it)
            }
        }
    }

    companion object {
        const val PREFS = "probe"
        const val KEY_LOG_TARGET = "log_target"
        const val KEY_LOG_ENABLED = "log_enabled"
        const val KEY_IMAGE_ENABLED = "image_enabled"
        const val KEY_IMAGE_MONITOR = "image_monitor"
    }
}
