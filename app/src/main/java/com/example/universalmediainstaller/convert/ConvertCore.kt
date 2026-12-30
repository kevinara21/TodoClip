package com.example.universalmediainstaller.convert

import android.content.Context
import android.net.Uri
import com.example.universalmediainstaller.editor.EditorExport
import com.example.universalmediainstaller.editor.EditorRenderer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

enum class InputKind { VIDEO, AUDIO, IMAGE }

/** What the user can do with a file. [kinds] are the inputs it applies to. */
enum class ConvertOp(val label: String, val optionLabel: String?, vararg val kinds: InputKind) {
    EXTRACT_AUDIO("Extraer audio (MP3, M4A…)", "Formato", InputKind.VIDEO),
    CONVERT_VIDEO("Convertir formato de video", "Formato", InputKind.VIDEO),
    COMPRESS("Comprimir para compartir", "Tamaño máximo", InputKind.VIDEO),
    MAKE_GIF("Crear GIF", "Ancho", InputKind.VIDEO),
    TRIM("Recortar", "Tipo de corte", InputKind.VIDEO, InputKind.AUDIO),
    MUTE("Eliminar el audio", null, InputKind.VIDEO),
    ROTATE("Rotar o voltear", "Giro", InputKind.VIDEO),
    SPEED("Cambiar la velocidad y el tono", "Velocidad y tono", InputKind.VIDEO, InputKind.AUDIO),
    FRAME("Extraer una imagen del video", "Formato", InputKind.VIDEO),
    MERGE("Unir en un solo archivo", "Formato", InputKind.VIDEO, InputKind.AUDIO),
    CONVERT_AUDIO("Convertir formato de audio", "Formato", InputKind.AUDIO),
    CONVERT_IMAGE("Convertir formato de imagen", "Formato", InputKind.IMAGE);

    /** Choices for the option menu; the first one is the default. */
    fun options(kind: InputKind): List<String> = when (this) {
        EXTRACT_AUDIO, CONVERT_AUDIO -> listOf("MP3", "M4A", "OPUS", "FLAC", "WAV")
        CONVERT_VIDEO -> listOf("MP4", "MKV", "WEBM", "MOV")
        MAKE_GIF -> listOf("480 px", "320 px", "640 px")
        COMPRESS -> listOf("16 MB · WhatsApp", "8 MB", "25 MB · Discord", "50 MB", "100 MB")
        TRIM -> listOf(CUT_EXACT, CUT_FAST)
        MUTE -> emptyList()
        ROTATE -> listOf(ROT_RIGHT, ROT_LEFT, ROT_180, FLIP_H, FLIP_V)
        SPEED -> SpeedOption.PRESETS.filter { !it.second.isNone }.map { (name, o) -> "$name: ${o.label}" } +
            listOf("2×", "1.5×", "0.5×", SPEED_CUSTOM)
        FRAME -> listOf("JPG", "PNG")
        MERGE -> if (kind == InputKind.AUDIO) listOf("MP3", "M4A") else listOf("MP4")
        CONVERT_IMAGE -> listOf("JPG", "PNG", "WEBP")
    }

    /** Uses the trim range (FRAME uses only its start as the moment of the photo). */
    val supportsTrim get() = this != CONVERT_IMAGE && this != MERGE
    /** Needs two or more files. */
    val multiOnly get() = this == MERGE
    /** Can be applied to many files one after another. */
    val batchOk get() = this != TRIM && this != FRAME && this != MERGE

    companion object {
        const val SPEED_CUSTOM = "Personalizar y escuchar…"
        const val CUT_EXACT = "Exacto"
        const val CUT_FAST = "Rápido, sin pérdida de calidad"
        const val ROT_RIGHT = "90° a la derecha"
        const val ROT_LEFT = "90° a la izquierda"
        const val ROT_180 = "180°"
        const val FLIP_H = "Voltear horizontal"
        const val FLIP_V = "Voltear vertical"

        /** Operations for one file, or for several files of the same [kind]. */
        fun forInput(kind: InputKind, count: Int) = values().filter { op ->
            kind in op.kinds && if (count > 1) op.batchOk || op.multiOnly else !op.multiOnly
        }
    }
}

/** Facts about a picked file. */
data class InputInfo(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val kind: InputKind,
    val durationSec: Double,
    val width: Int,
    val height: Int
) {
    val extension get() = name.substringAfterLast('.', "").lowercase().ifBlank {
        when (kind) { InputKind.VIDEO -> "mp4"; InputKind.AUDIO -> "m4a"; InputKind.IMAGE -> "jpg" }
    }
    val baseName get() = name.substringBeforeLast('.').ifBlank { "archivo" }
}

/** One conversion. MERGE reads [input] followed by [extraInputs]. */
data class ConvertRequest(
    val input: InputInfo,
    val op: ConvertOp,
    val option: String,
    val startSec: Double,
    val endSec: Double,
    val extraInputs: List<InputInfo> = emptyList()
) {
    val clipSec get() = if (input.durationSec > 0) max(0.02, endSec - startSec) else 0.0
    val isTrimmed get() = input.durationSec > 0 && (startSec > 0.005 || endSec < input.durationSec - 0.005)
    val allInputs get() = listOf(input) + extraInputs
    val sound get() = SpeedOption.parse(option)
    val speedFactor get() = sound.speed.toDouble()
}

enum class ConvertStatus(val isFinished: Boolean) {
    PREPARING(false), RUNNING(false), SAVING(false), DONE(true), FAILED(true), CANCELED(true)
}

data class ConvertJob(
    val inputName: String,
    val outputName: String,
    val status: ConvertStatus,
    /** 0–100, or -1 when the length is unknown. */
    val progress: Float = 0f,
    val message: String = "",
    val resultUri: String = "",
    val resultMime: String = "",
    /** Position in a batch (1-based) and its size. */
    val index: Int = 1,
    val total: Int = 1,
    val savedCount: Int = 0,
    /** Started from the timeline editor. */
    val isEdit: Boolean = false
) {
    /** The finished file; null when there is none. */
    val result: Uri? get() = resultUri.takeIf { it.isNotBlank() }?.let(Uri::parse)
}

/** The single conversion the app runs at a time, shared by the screen and [ConvertService]. */
object ConvertRepository {
    private val _job = MutableStateFlow<ConvertJob?>(null)
    val job: StateFlow<ConvertJob?> = _job.asStateFlow()

    /** Handed from the screen to the service when a conversion starts. */
    @Volatile var pendingRequests: List<ConvertRequest> = emptyList()
    /** The same, for an export from the editor. */
    @Volatile var pendingEdit: EditorExport? = null

    fun set(job: ConvertJob?) { _job.value = job }
    fun update(transform: (ConvertJob) -> ConvertJob) { _job.value?.let { _job.value = transform(it) } }
    val isBusy get() = _job.value?.status?.isFinished == false
}

/** A file picked in the library and waiting for the Convert tab. */
object ConvertInputBus {
    val pending = MutableStateFlow<Uri?>(null)
    /** Set by the "Convertir archivo" shortcut to open the file picker. */
    val openPicker = MutableStateFlow(false)
}

/** Builds FFmpeg arguments for a [ConvertRequest]. */
object FFmpegArgs {

    fun outputExtension(r: ConvertRequest): String = when (r.op) {
        ConvertOp.EXTRACT_AUDIO, ConvertOp.CONVERT_AUDIO, ConvertOp.CONVERT_VIDEO, ConvertOp.CONVERT_IMAGE,
        ConvertOp.FRAME, ConvertOp.MERGE -> r.option.lowercase()
        ConvertOp.MAKE_GIF -> "gif"
        ConvertOp.COMPRESS, ConvertOp.ROTATE -> "mp4"
        ConvertOp.MUTE -> r.input.extension
        ConvertOp.TRIM -> when {
            r.option == ConvertOp.CUT_FAST -> r.input.extension
            r.input.kind == InputKind.AUDIO -> audioExtension(r.input.extension)
            r.input.extension in listOf("mp4", "mov", "mkv", "m4v") -> r.input.extension
            else -> "mp4"
        }
        ConvertOp.SPEED -> if (r.input.kind == InputKind.AUDIO) audioExtension(r.input.extension) else "mp4"
    }

    /** Audio formats we can write; anything else becomes M4A. */
    private fun audioExtension(ext: String) =
        if (ext.uppercase() in listOf("MP3", "M4A", "OPUS", "FLAC", "WAV")) ext else "m4a"

    fun outputName(r: ConvertRequest): String {
        val suffix = when (r.op) {
            ConvertOp.COMPRESS -> "_comprimido"
            ConvertOp.TRIM -> "_recorte"
            ConvertOp.MUTE -> "_sin_audio"
            ConvertOp.ROTATE -> "_rotado"
            ConvertOp.SPEED -> "_x" + r.sound.speedLabel.removeSuffix("×") +
                r.sound.pitch.roundToInt().let { if (it == 0) "" else String.format(Locale.US, "_tono%+d", it) }
            ConvertOp.FRAME -> "_foto_" + r.startSec.roundToInt() + "s"
            ConvertOp.MERGE -> "_unido"
            else -> if (r.isTrimmed) "_recorte" else ""
        }
        return "${r.input.baseName}$suffix.${outputExtension(r)}"
    }

    /** How many seconds of output FFmpeg will write, for the progress bar. */
    fun expectedSeconds(r: ConvertRequest): Double = when (r.op) {
        ConvertOp.MERGE -> r.allInputs.sumOf { it.durationSec }
        ConvertOp.SPEED -> r.clipSec / r.speedFactor
        ConvertOp.FRAME, ConvertOp.CONVERT_IMAGE -> 0.0
        else -> r.clipSec
    }

    fun build(r: ConvertRequest, input: File, output: File, extra: List<File> = emptyList()): List<String> {
        val args = mutableListOf("-hide_banner", "-nostdin", "-y", "-progress", "pipe:1", "-nostats")
        when {
            r.op == ConvertOp.FRAME -> if (r.startSec > 0) args += listOf("-ss", sec(r.startSec))
            r.op.supportsTrim && r.isTrimmed && r.startSec > 0 -> args += listOf("-ss", sec(r.startSec))
        }
        args += listOf("-i", input.absolutePath)
        extra.forEach { args += listOf("-i", it.absolutePath) }
        if (r.op.supportsTrim && r.op != ConvertOp.FRAME && r.isTrimmed) args += listOf("-t", sec(r.clipSec))

        when (r.op) {
            ConvertOp.EXTRACT_AUDIO, ConvertOp.CONVERT_AUDIO -> {
                args += listOf("-vn", "-map_metadata", "0")
                args += audioCodec(r.option)
            }
            ConvertOp.CONVERT_VIDEO -> when (r.option) {
                "MKV" -> args += listOf("-map", "0", "-c", "copy")
                "WEBM" -> args += listOf(
                    "-c:v", "libvpx", "-deadline", "realtime", "-cpu-used", "8", "-b:v", "2M",
                    "-c:a", "libopus", "-b:a", "128k"
                )
                else -> {
                    args += h264(crf = 23) + listOf("-c:a", "aac", "-b:a", "160k")
                    if (r.option == "MP4") args += listOf("-movflags", "+faststart")
                }
            }
            ConvertOp.MAKE_GIF -> {
                val w = r.option.filter { it.isDigit() }.toIntOrNull() ?: 480
                args += listOf(
                    "-an", "-vf",
                    "fps=15,scale='min($w,iw)':-2:flags=lanczos,split[a][b];[a]palettegen[p];[b][p]paletteuse",
                    "-loop", "0"
                )
            }
            ConvertOp.COMPRESS -> {
                val targetMb = r.option.substringBefore(' ').toIntOrNull() ?: 16
                val plan = compressPlan(targetMb, r.clipSec, r.input.width, r.input.height)
                args += h264(crf = null) + listOf(
                    "-b:v", "${plan.videoKbps}k", "-maxrate", "${plan.videoKbps}k", "-bufsize", "${plan.videoKbps * 2}k",
                    "-c:a", "aac", "-b:a", "${plan.audioKbps}k", "-movflags", "+faststart"
                )
                if (plan.width > 0) args += listOf("-vf", "scale=${plan.width}:${plan.height}")
            }
            // Stream copy: instant and lossless, cuts land on the nearest keyframe.
            ConvertOp.TRIM -> if (r.option != ConvertOp.CUT_FAST) {
                args += if (r.input.kind == InputKind.AUDIO) listOf("-vn", "-map_metadata", "0") + audioCodec(outputExtension(r).uppercase())
                else h264(crf = 18) + listOf("-c:a", "aac", "-b:a", "192k") + if (outputExtension(r) == "mkv") emptyList() else listOf("-movflags", "+faststart")
            } else args += listOf("-c", "copy", "-avoid_negative_ts", "make_zero")
            ConvertOp.MUTE -> args += listOf("-map", "0:v", "-c:v", "copy", "-an")
            ConvertOp.ROTATE -> {
                val filter = when (r.option) {
                    ConvertOp.ROT_LEFT -> "transpose=2"
                    ConvertOp.ROT_180 -> "transpose=1,transpose=1"
                    ConvertOp.FLIP_H -> "hflip"
                    ConvertOp.FLIP_V -> "vflip"
                    else -> "transpose=1"
                }
                args += listOf("-vf", filter) + h264(crf = 20) +
                    listOf("-c:a", "aac", "-b:a", "160k", "-metadata:s:v", "rotate=0", "-movflags", "+faststart")
            }
            ConvertOp.SPEED -> {
                val f = String.format(Locale.US, "%.4f", r.speedFactor)
                val sound = "aresample=48000," + EditorRenderer.soundFilter(r.sound.speed, r.sound.pitch).trimEnd(',').ifEmpty { "anull" }
                if (r.input.kind == InputKind.AUDIO) {
                    args += listOf("-vn", "-filter:a", sound, "-map_metadata", "0")
                    args += audioCodec(outputExtension(r).uppercase())
                } else {
                    args += listOf("-filter:v", "setpts=PTS/$f", "-filter:a", sound) + h264(crf = 22) +
                        listOf("-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart")
                }
            }
            ConvertOp.FRAME -> {
                args += listOf("-frames:v", "1")
                if (r.option == "JPG") args += listOf("-q:v", "2")
            }
            ConvertOp.MERGE -> args += mergeArgs(r)
            ConvertOp.CONVERT_IMAGE -> {
                args += listOf("-frames:v", "1")
                args += when (r.option) {
                    "JPG" -> listOf("-q:v", "2")
                    "WEBP" -> listOf("-quality", "85")
                    else -> emptyList()
                }
            }
        }
        args += output.absolutePath
        return args
    }

    /** Joins every input end to end; videos are fitted to the first one's frame size. */
    private fun mergeArgs(r: ConvertRequest): List<String> {
        val n = r.allInputs.size
        val audioNorm = "aformat=sample_rates=44100:channel_layouts=stereo"
        val graph = StringBuilder()
        if (r.input.kind == InputKind.AUDIO) {
            for (i in 0 until n) graph.append("[$i:a:0]$audioNorm[a$i];")
            for (i in 0 until n) graph.append("[a$i]")
            graph.append("concat=n=$n:v=0:a=1[a]")
            return listOf("-filter_complex", graph.toString(), "-map", "[a]") + audioCodec(r.option)
        }
        fun even(v: Int) = max(2, v / 2 * 2)
        val w = if (r.input.width > 0) even(r.input.width) else 1280
        val h = if (r.input.height > 0) even(r.input.height) else 720
        for (i in 0 until n) {
            graph.append(
                "[$i:v:0]scale=$w:$h:force_original_aspect_ratio=decrease,pad=$w:$h:(ow-iw)/2:(oh-ih)/2," +
                    "setsar=1,fps=30,format=yuv420p[v$i];[$i:a:0]$audioNorm[a$i];"
            )
        }
        for (i in 0 until n) graph.append("[v$i][a$i]")
        graph.append("concat=n=$n:v=1:a=1[v][a]")
        return listOf("-filter_complex", graph.toString(), "-map", "[v]", "-map", "[a]") + h264(crf = 22) +
            listOf("-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart")
    }

    private fun audioCodec(format: String) = when (format) {
        "MP3" -> listOf("-c:a", "libmp3lame", "-q:a", "2")
        "M4A" -> listOf("-c:a", "aac", "-b:a", "192k")
        "OPUS" -> listOf("-c:a", "libopus", "-b:a", "128k")
        "FLAC" -> listOf("-c:a", "flac")
        else -> listOf("-c:a", "pcm_s16le")
    }

    private fun h264(crf: Int?) = buildList {
        addAll(listOf("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p"))
        if (crf != null) addAll(listOf("-crf", crf.toString()))
    }

    data class CompressPlan(val videoKbps: Int, val audioKbps: Int, val width: Int, val height: Int)

    /**
     * Picks a bitrate that lands under [targetMb] for a clip of [seconds], and lowers the
     * resolution when the bitrate is too small for it to look decent.
     */
    fun compressPlan(targetMb: Int, seconds: Double, srcW: Int, srcH: Int): CompressPlan {
        val audio = if (targetMb <= 8) 64 else 96
        val totalKbps = if (seconds > 0) (targetMb * 8192 * 0.93 / seconds).toInt() else 2000
        val video = (totalKbps - audio).coerceIn(120, 8000)
        val maxSide = when {
            video < 400 -> 640
            video < 900 -> 854
            video < 2500 -> 1280
            else -> 1920
        }
        if (srcW <= 0 || srcH <= 0 || max(srcW, srcH) <= maxSide) return CompressPlan(video, audio, 0, 0)
        val scale = maxSide.toDouble() / max(srcW, srcH)
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        return CompressPlan(video, audio, even(srcW * scale), even(srcH * scale))
    }

    private fun sec(v: Double) = String.format(Locale.US, "%.3f", v)
}

/** Runs the FFmpeg binary that ships with the youtubedl-android engine. */
object FFmpegRunner {

    data class Result(val exitCode: Int, val log: String)

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    private fun libraryPath(ctx: Context): String {
        val packages = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        return listOf("python", "ffmpeg", "aria2c").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
    }

    private fun builder(ctx: Context, args: List<String>) = ProcessBuilder(listOf(binary(ctx).absolutePath) + args).apply {
        environment()["LD_LIBRARY_PATH"] = libraryPath(ctx)
        environment()["TMPDIR"] = ctx.cacheDir.absolutePath
    }

    /** Starts FFmpeg for a caller that reads its output as data. */
    fun open(ctx: Context, args: List<String>): Process =
        builder(ctx, args).redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()

    /**
     * Blocking. [onTimeSec] receives how many seconds of output FFmpeg has written,
     * [onStarted] the process so the caller can cancel it.
     */
    fun run(
        ctx: Context,
        args: List<String>,
        onStarted: (Process) -> Unit = {},
        onTimeSec: (Double) -> Unit = {}
    ): Result {
        val process = builder(ctx, args).redirectErrorStream(true).start()
        onStarted(process)
        val tail = ArrayDeque<String>()
        process.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                when {
                    line.startsWith("out_time_us=") || line.startsWith("out_time_ms=") ->
                        line.substringAfter('=').toLongOrNull()?.let { if (it >= 0) onTimeSec(it / 1_000_000.0) }
                    line.contains('=') && !line.contains(' ') -> Unit // other -progress keys
                    else -> {
                        tail.addLast(line)
                        if (tail.size > 40) tail.removeFirst()
                    }
                }
            }
        }
        return Result(process.waitFor(), tail.joinToString("\n"))
    }
}
