package com.example.universalmediainstaller.convert

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/** What the trimming strip draws, read straight from the picked file without copying it. All blocking. */
object TrimMedia {
    const val BIN_MS = 10

    /**
     * Fills [out], the loudest sample of every [BIN_MS], as the sound is decoded; the caller can draw
     * it meanwhile. False when the file has no sound that can be read.
     */
    fun readPeaks(ctx: Context, uri: Uri, out: ShortArray, isStopped: () -> Boolean, onProgress: () -> Unit): Boolean {
        val source = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            source.setDataSource(ctx, uri, null)
            val track = (0 until source.trackCount).firstOrNull {
                source.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return false
            source.selectTrack(track)
            val format = source.getTrackFormat(track)
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            c.configure(format, null, null, 0)
            c.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false
            val info = MediaCodec.BufferInfo()
            var sentAll = false
            var shownAt = 0L
            while (!isStopped()) {
                if (!sentAll) {
                    val i = c.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = source.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sentAll = true
                        } else {
                            c.queueInputBuffer(i, 0, n, source.sampleTime, 0)
                            source.advance()
                        }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
                if (o < 0) continue
                val bytes = c.getOutputBuffer(o)
                if (bytes != null && info.size > 0) {
                    bytes.position(info.offset).limit(info.offset + info.size)
                    bytes.order(ByteOrder.nativeOrder())
                    val shorts = if (isFloat) null else bytes.asShortBuffer()
                    val floats = if (isFloat) bytes.asFloatBuffer() else null
                    val count = shorts?.remaining() ?: floats!!.remaining()
                    val perMs = rate * channels / 1000.0
                    val startMs = info.presentationTimeUs / 1000.0
                    for (s in 0 until count) {
                        val v = if (shorts != null) abs(shorts.get(s).toInt()) else (abs(floats!!.get(s)) * 32767).toInt()
                        val bin = ((startMs + s / perMs) / BIN_MS).toInt()
                        if (bin in out.indices && v > out[bin]) out[bin] = v.coerceAtMost(32767).toShort()
                    }
                }
                c.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                val now = System.currentTimeMillis()
                if (now - shownAt > 300) { shownAt = now; onProgress() }
            }
            return true
        } catch (_: Exception) {
            return false
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            source.release()
        }
    }

    fun readThumbs(ctx: Context, uri: Uri, durationMs: Long, out: Array<Bitmap?>, sidePx: Int, isStopped: () -> Boolean, onProgress: () -> Unit) {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, uri)
            for (i in out.indices) {
                if (isStopped()) return
                val us = (durationMs * (2 * i + 1) / (2 * out.size)) * 1000
                out[i] = runCatching {
                    if (Build.VERSION.SDK_INT >= 27) mmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, sidePx, sidePx)
                    else mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let {
                        val k = sidePx.toFloat() / max(it.width, it.height)
                        Bitmap.createScaledBitmap(it, max(1, (it.width * k).toInt()), max(1, (it.height * k).toInt()), true)
                    }
                }.getOrNull()
                onProgress()
            }
        } catch (_: Exception) {
            // The strip is drawn without pictures.
        } finally {
            runCatching { mmr.release() }
        }
    }
}
