package com.gcoffland.obdpublisher

import android.app.Application
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory

class ObdTelemetryApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        val prefs = DaemonPrefs.getInstance(this)
        AppLogger.setRedactedSecret(prefs.current.mqttPassword)
        AppLogger.i(
            LogCategory.SERVICE,
            "OBD Publisher application process initialized (v${BuildConfig.VERSION_NAME})"
        )
    }
}
