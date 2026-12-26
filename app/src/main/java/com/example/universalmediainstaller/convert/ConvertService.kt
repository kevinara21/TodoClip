package com.example.universalmediainstaller.convert

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.universalmediainstaller.MainActivity
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.DownloadRepository
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.download.DownloadService
import com.example.universalmediainstaller.download.MediaStorage
import com.example.universalmediainstaller.editor.EditorExport
import com.example.universalmediainstaller.editor.EditorRenderer
import com.example.universalmediainstaller.editor.LayerRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Foreground service that runs one FFmpeg conversion so it survives leaving the app. */
class ConvertService : Service() {

    companion object {
        private const val NOTIF_ID = 4301
        private const val ACTION_START = "umd.convert.START"
        private const val ACTION_CANCEL = "umd.convert.CANCEL"

        /** Runs [requests] one after another (a batch when there is more than one). */
        fun start(context: Context, requests: List<ConvertRequest>) {
            if (requests.isEmpty()) return
            ConvertRepository.pendingRequests = requests
            val first = requests.first()
            ConvertRepository.set(
                ConvertJob(first.input.name, FFmpegArgs.outputName(first), ConvertStatus.PREPARING, -1f, total = requests.size)
            )
            ContextCompat.startForegroundService(
                context, Intent(context, ConvertService::class.java).setAction(ACTION_START)
            )
        }

        /** Renders the editor's timeline. */
        fun startEdit(context: Context, export: EditorExport) {
            ConvertRepository.pendingEdit = export
            ConvertRepository.set(ConvertJob(export.outputName, export.outputName, ConvertStatus.PREPARING, 0f, isEdit = true))
            ContextCompat.startForegroundService(
                context, Intent(context, ConvertService::class.java).setAction(ACTION_START)
            )
        }

        fun cancel(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, ConvertService::class.java).setAction(ACTION_CANCEL)
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var process: Process? = null
    @Volatile private var canceled = false
    @Volatile private var running = false
    private var lastNotifyAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = ConvertRepository.job.value
        goForeground(current?.outputName ?: getString(R.string.convert_preparing), -1)

        when (intent?.action) {
            ACTION_CANCEL -> {
                canceled = true
                process?.destroy()
                if (!running) finish()
            }
            ACTION_START -> {
                val requests = ConvertRepository.pendingRequests
                ConvertRepository.pendingRequests = emptyList()
                val edit = ConvertRepository.pendingEdit
                ConvertRepository.pendingEdit = null
                if ((requests.isEmpty() && edit == null) || running) {
                    if (!running) finish()
                } else {
                    running = true
                    canceled = false
                    scope.launch { if (edit != null) exportEdit(edit) else convertAll(requests) }
                }
            }
            else -> if (!running) finish()
        }
        return START_NOT_STICKY
    }

    private fun convertAll(requests: List<ConvertRequest>) {
        val total = requests.size
        var saved = 0
        var lastError = ""
        var last: MediaStorage.SavedFile? = null
        try {
            Engine.ensureInit(applicationContext)
            for ((index, r) in requests.withIndex()) {
                if (canceled) break
                val outName = FFmpegArgs.outputName(r)
                ConvertRepository.update {
                    it.copy(
                        inputName = r.input.name, outputName = outName, status = ConvertStatus.PREPARING,
                        progress = -1f, index = index + 1, total = total, message = ""
                    )
                }
                try {
                    last = convertOne(r, outName, index + 1, total)
                    saved++
                } catch (e: Exception) {
                    if (canceled) break
                    lastError = e.message?.takeIf { e is IllegalStateException } ?: "No se pudo convertir el archivo."
                    AppLog.log(AppLog.Level.ERROR, "Conversión fallida (${r.input.name}): ${e.message}")
                    if (total == 1) throw e
                }
            }
            when {
                canceled -> {
                    ConvertRepository.update { it.copy(status = ConvertStatus.CANCELED, message = "", savedCount = saved) }
                    AppLog.log(AppLog.Level.WARN, "Conversión cancelada")
                }
                saved == 0 -> {
                    ConvertRepository.update { it.copy(status = ConvertStatus.FAILED, message = lastError) }
                    notifyDone(getString(R.string.convert_failed), lastError)
                }
                else -> {
                    val done = last!!
                    ConvertRepository.update {
                        it.copy(
                            status = ConvertStatus.DONE, progress = 100f, outputName = done.name,
                            resultUri = done.uri.toString(), resultMime = done.mime, savedCount = saved,
                            message = if (saved < total) getString(R.string.convert_batch_partial, saved, total) else ""
                        )
                    }
                    notifyDone(
                        getString(R.string.convert_done),
                        if (total > 1) getString(R.string.convert_batch_done, saved) else done.name
                    )
                }
            }
        } catch (e: Exception) {
            if (canceled) {
                ConvertRepository.update { it.copy(status = ConvertStatus.CANCELED, message = "") }
                AppLog.log(AppLog.Level.WARN, "Conversión cancelada")
            } else {
                val msg = e.message?.takeIf { e is IllegalStateException } ?: "No se pudo convertir el archivo."
                ConvertRepository.update { it.copy(status = ConvertStatus.FAILED, message = msg) }
                AppLog.log(AppLog.Level.ERROR, "Conversión fallida: ${e.message}")
                notifyDone(getString(R.string.convert_failed), msg)
            }
        } finally {
            running = false
            finish()
        }
    }

    /** Runs the editor's plan step by step and saves the result to the library. */
    private fun exportEdit(e: EditorExport) {
        val workDir = File(cacheDir, "editor_export").apply { deleteRecursively(); mkdirs() }
        try {
            Engine.ensureInit(applicationContext)
            val output = File(workDir, "result.${e.format.extension}")
            val plan = EditorRenderer.plan(e, workDir, output)
            plan.lists.forEach { (file, text) -> file.writeText(text) }
            val totalWeight = plan.steps.sumOf { it.weight }
            var done = 0.0
            ConvertRepository.update { it.copy(status = ConvertStatus.RUNNING) }
            AppLog.log(AppLog.Level.INFO, "Exportando ${e.outputName} (${plan.steps.size} pasos)")
            val layers = LayerRenderer()
            for (step in plan.steps) {
                if (canceled) throw InterruptedException()
                var feeder: Thread? = null
                var feedError: Throwable? = null
                val onStarted = { p: Process ->
                    process = p
                    // FFmpeg takes the layers' frames from its input while this thread follows its progress.
                    step.overlay?.let { feed ->
                        feeder = thread(name = "editor-layers") {
                            try {
                                p.outputStream.use { layers.feed(applicationContext, feed, e.project.layers, it) }
                            } catch (_: IOException) {
                                // FFmpeg ended first; its exit code tells why.
                            } catch (t: Throwable) {
                                feedError = t
                                p.destroy()
                            }
                        }
                    }
                    Unit
                }
                val result = FFmpegRunner.run(applicationContext, step.args, onStarted) { seconds ->
                    val part = (seconds / step.seconds).coerceIn(0.0, 1.0) * step.weight
                    val pct = ((done + part) / totalWeight * 100).toFloat().coerceIn(0f, 99.5f)
                    ConvertRepository.update { it.copy(progress = maxOf(it.progress, pct)) }
                    notifyProgress(e.outputName, pct.roundToInt())
                }
                process = null
                feeder?.join()
                if (canceled) throw InterruptedException()
                feedError?.let {
                    AppLog.log(AppLog.Level.ERROR, "Capas: $it")
                    throw IllegalStateException(
                        if (it is OutOfMemoryError) "La memoria disponible no es suficiente para esta resolución. Seleccione una menor."
                        else "No se pudieron dibujar los textos e imágenes."
                    )
                }
                if (result.exitCode != 0) {
                    Log.e("ConvertService", result.log)
                    AppLog.log(AppLog.Level.ERROR, "FFmpeg: " + result.log.lines().takeLast(3).joinToString(" | ").take(400))
                    throw IllegalStateException(friendlyError(result.log))
                }
                done += step.weight
            }
            ConvertRepository.update { it.copy(status = ConvertStatus.SAVING, progress = 100f) }
            // Drop the pieces first: saving needs room for one more copy.
            workDir.listFiles()?.filter { it != output }?.forEach { it.delete() }
            val named = File(workDir, e.outputName)
            if (!output.renameTo(named)) throw IllegalStateException("No se pudo guardar el archivo.")
            val saved = MediaStorage.saveToDownloads(applicationContext, named)
            DownloadRepository.notifyLibraryChanged()
            AppLog.log(AppLog.Level.OK, "Exportado: ${saved.name}")
            ConvertRepository.update {
                it.copy(status = ConvertStatus.DONE, outputName = saved.name, resultUri = saved.uri.toString(), resultMime = saved.mime, savedCount = 1)
            }
            notifyDone(getString(R.string.convert_done), saved.name)
        } catch (ex: Exception) {
            if (canceled) {
                ConvertRepository.update { it.copy(status = ConvertStatus.CANCELED, message = "") }
                AppLog.log(AppLog.Level.WARN, "Exportación cancelada")
            } else {
                val msg = ex.message?.takeIf { ex is IllegalStateException } ?: "No se pudo completar la exportación."
                ConvertRepository.update { it.copy(status = ConvertStatus.FAILED, message = msg) }
                AppLog.log(AppLog.Level.ERROR, "Exportación fallida: ${ex.message}")
                notifyDone(getString(R.string.convert_failed), msg)
            }
        } finally {
            workDir.deleteRecursively()
            running = false
            finish()
        }
    }

    /** Converts one request and saves the result to the library. */
    private fun convertOne(r: ConvertRequest, outName: String, index: Int, total: Int): MediaStorage.SavedFile {
        val workDir = File(cacheDir, "convert").apply { deleteRecursively(); mkdirs() }
        try {
            // FFmpeg runs as its own process and can't read content:// links, so copy the inputs first.
            val copies = r.allInputs.mapIndexed { i, info ->
                val f = File(workDir, "input$i.${info.extension}")
                contentResolver.openInputStream(info.uri)?.use { src -> f.outputStream().use { src.copyTo(it) } }
                    ?: throw IllegalStateException("No se pudo leer ${info.name}")
                if (canceled) throw InterruptedException()
                f
            }

            val output = File(workDir, outName)
            val expected = FFmpegArgs.expectedSeconds(r)
            ConvertRepository.update { it.copy(status = ConvertStatus.RUNNING, progress = if (expected > 0) 0f else -1f) }
            AppLog.log(AppLog.Level.INFO, "Convirtiendo ${r.input.name} → $outName")
            val title = if (total > 1) "$outName ($index/$total)" else outName

            val result = FFmpegRunner.run(
                applicationContext,
                FFmpegArgs.build(r, copies.first(), output, copies.drop(1)),
                onStarted = { process = it }
            ) { seconds ->
                if (expected <= 0) return@run
                val pct = (seconds / expected * 100).toFloat().coerceIn(0f, 99.5f)
                ConvertRepository.update { it.copy(progress = maxOf(it.progress, pct)) }
                notifyProgress(title, pct.roundToInt())
            }
            process = null
            if (canceled) throw InterruptedException()
            if (result.exitCode != 0 || !output.exists() || output.length() == 0L) {
                Log.e("ConvertService", result.log)
                AppLog.log(AppLog.Level.ERROR, "FFmpeg: " + result.log.lines().takeLast(3).joinToString(" | ").take(400))
                throw IllegalStateException(friendlyError(result.log))
            }

            ConvertRepository.update { it.copy(status = ConvertStatus.SAVING, progress = 100f) }
            val saved = MediaStorage.saveToDownloads(applicationContext, output)
            DownloadRepository.notifyLibraryChanged()
            AppLog.log(AppLog.Level.OK, "Conversión completada: ${saved.name}")
            return saved
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun friendlyError(log: String): String = when {
        log.contains("No space left", true) -> "No hay espacio suficiente en el teléfono."
        log.contains("Invalid data found", true) -> "El archivo está dañado o no es compatible."
        log.contains("Unknown encoder", true) || log.contains("Encoder not found", true) ->
            "Este formato no está disponible en la versión de FFmpeg de la aplicación."
        log.contains("does not contain any stream", true) || log.contains("Output file is empty", true) ||
            log.contains("matches no streams", true) -> "El archivo no tiene la pista necesaria (por ejemplo, un video sin audio)."
        else -> "No se pudo convertir el archivo. Consulte Ajustes → Ver registro."
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------ notifications

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun progressNotification(title: String, pct: Int) =
        NotificationCompat.Builder(this, DownloadService.CHANNEL_PROGRESS)
            .setContentTitle(title)
            .setContentText(if (pct < 0) getString(R.string.convert_preparing) else getString(R.string.convert_progress, pct))
            .setSmallIcon(R.drawable.ic_transform)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openApp())
            .setProgress(100, pct.coerceIn(0, 100), pct < 0)
            .addAction(
                R.drawable.ic_close, getString(R.string.action_cancel),
                PendingIntent.getService(
                    this, 2, Intent(this, ConvertService::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()

    private fun goForeground(title: String, pct: Int) {
        val n = progressNotification(title, pct)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun notifyProgress(title: String, pct: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifyAt < 800) return
        lastNotifyAt = now
        post(NOTIF_ID, progressNotification(title, pct))
    }

    private fun notifyDone(title: String, text: String) {
        post(
            NOTIF_ID + 1,
            NotificationCompat.Builder(this, DownloadService.CHANNEL_DONE)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_transform)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build()
        )
    }

    private fun post(id: Int, n: android.app.Notification) {
        try {
            NotificationManagerCompat.from(this).notify(id, n)
        } catch (_: SecurityException) {
        }
    }

    override fun onDestroy() {
        process?.destroy()
        scope.cancel()
        super.onDestroy()
    }
}
