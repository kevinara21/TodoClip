package com.example.universalmediainstaller

import android.app.Application
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.download.DownloadService
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UmdApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppSettings.applyTheme(this)
        DynamicColors.applyToActivitiesIfAvailable(
            this,
            DynamicColorsOptions.Builder()
                .setPrecondition { _, _ -> AppSettings.dynamicColors(this) }
                .build()
        )
        DownloadService.createChannels(this)

        // Unpacking the engine takes a few seconds the first time; do it off the main thread.
        appScope.launch {
            try {
                Engine.ensureInit(this@UmdApp)
                AppLog.log(AppLog.Level.OK, "Motor yt-dlp / FFmpeg listo.")
                if (AppSettings.engineUpdateDue(this@UmdApp)) {
                    AppLog.log(AppLog.Level.INFO, Engine.update(this@UmdApp))
                }
            } catch (e: Exception) {
                AppLog.log(AppLog.Level.ERROR, "Fallo al iniciar o actualizar el motor: ${e.message}")
            }
        }
    }
}
