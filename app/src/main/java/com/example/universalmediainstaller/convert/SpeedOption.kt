package com.example.universalmediainstaller.convert

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** A speed and a change of tone in semitones, and how they are written: "0.85× · −3 semitonos". */
data class SpeedOption(val speed: Float, val pitch: Float) {
    val speedLabel get() = String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.') + "×"
    val pitchLabel: String get() {
        val n = pitch.roundToInt()
        return (if (n > 0) "+" else if (n < 0) "−" else "") + abs(n) + if (abs(n) == 1) " semitono" else " semitonos"
    }
    val label get() = if (pitch.roundToInt() == 0) speedLabel else "$speedLabel · $pitchLabel"
    val isNone get() = speed == 1f && pitch == 0f

    companion object {
        val PRESETS = listOf(
            "Original" to SpeedOption(1f, 0f),
            "Slowed" to SpeedOption(0.85f, -3f),
            "Slowed suave" to SpeedOption(0.92f, -1f),
            "Slowed intenso" to SpeedOption(0.75f, -5f),
            "Más lento, mismo tono" to SpeedOption(0.85f, 0f),
            "Sped up" to SpeedOption(1.25f, 4f),
            "Nightcore" to SpeedOption(1.2f, 3f),
            "Más rápido, mismo tono" to SpeedOption(1.25f, 0f),
            "Tono grave" to SpeedOption(1f, -4f),
            "Tono agudo" to SpeedOption(1f, 4f)
        )
        private val SPEED = Regex("""([\d.]+)×""")
        private val PITCH = Regex("""([+−]?)(\d+) semitono""")

        fun parse(text: String): SpeedOption {
            val pitch = PITCH.find(text)?.let { m -> m.groupValues[2].toFloat() * if (m.groupValues[1] == "−") -1 else 1 } ?: 0f
            return SpeedOption(SPEED.find(text)?.groupValues?.get(1)?.toFloatOrNull() ?: 1f, pitch)
        }
    }
}
