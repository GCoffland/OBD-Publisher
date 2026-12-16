package games.nullpointer.obdtelemetry

import android.app.Application
import games.nullpointer.obdtelemetry.config.DaemonPrefs
import games.nullpointer.obdtelemetry.log.AppLogger
import games.nullpointer.obdtelemetry.log.LogCategory

class ObdTelemetryApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        val prefs = DaemonPrefs.getInstance(this)
        AppLogger.setRedactedSecret(prefs.current.mqttPassword)
        AppLogger.i(
            LogCategory.SERVICE,
            "OBDTelemetryDaemon application process initialized (v${BuildConfig.VERSION_NAME})"
        )
    }
}
