package com.example.universalmediainstaller.editor

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

enum class LayerKind { TEXT, IMAGE, RECT, CIRCLE, TRIANGLE, STAR, LINE, DRAW, VIDEO, AUDIO;

    val isShape get() = this in RECT..LINE
    /** Plays a file. */
    val isMedia get() = this == VIDEO || this == AUDIO
}

/** How a layer enters; played backwards it is how it leaves. */
enum class Motion(val label: String) {
    NONE("Ninguna"), FADE("Aparición gradual"), FROM_LEFT("Desde la izquierda"), FROM_RIGHT("Desde la derecha"),
    FROM_TOP("Desde arriba"), FROM_BOTTOM("Desde abajo"), ZOOM("Ampliar"), POP("Resorte"), DROP("Caída con rebote"),
    SPIN("Giro"), TYPE("Máquina de escribir")
}

/** Movement that repeats for as long as the layer is on screen. */
enum class Loop(val label: String) {
    NONE("Ninguno"), PULSE("Latido"), FLOAT("Flotar"), SWING("Balanceo"), SHAKE("Temblor"), BLINK("Parpadeo"), ROTATE("Giro continuo")
}

/** Text, a picture, a shape or another video over the video; also sound that does not fit on the audio track. */
data class Layer(
    val id: Long,
    val kind: LayerKind,
    val startMs: Long,
    val durationMs: Long,
    val text: String = "",
    val imagePath: String = "",
    val color: Int = -1,
    /** Box behind the text; 0 means none. */
    val boxColor: Int = 0,
    val outline: Boolean = true,
    /** Index in [LayerRenderer.FONTS]. */
    val font: Int = 0,
    override val base: Pose = Pose(),
    override val keys: List<PoseKey> = emptyList(),
    val enter: Motion = Motion.POP,
    val exit: Motion = Motion.FADE,
    val loop: Loop = Loop.NONE,
    val motionMs: Long = 500,
    override val mask: Mask? = null,
    /** Only for drawings. */
    val strokes: List<Stroke> = emptyList(),
    /** File of a video or sound, where in it the layer starts, and its width divided by its height. */
    val mediaId: String = "",
    val inMs: Long = 0,
    val volume: Float = 1f,
    val aspect: Float = 1f,
    /** As in [Clip]. */
    val speed: Float = 1f,
    val pitch: Float = 0f
) : Posed<Layer> {
    val endMs get() = startMs + durationMs
    /** The stretch of the file it plays. */
    fun asClip() = Clip(id, mediaId, inMs, inMs + fileTime(durationMs, speed), startMs, volume, speed = speed, pitch = pitch,
        lengthMs = if (speed == 1f) 0 else durationMs)
    fun isActiveAt(ms: Long) = ms >= startMs && ms < endMs

    /** What is drawn: the pose with its animations, and how much of the text has been typed. */
    data class Shown(val pose: Pose, val typed: Float)

    override fun local(ms: Long) = ms - startMs
    override fun withMotion(base: Pose, keys: List<PoseKey>) = copy(base = base, keys = keys)

    fun shownAt(ms: Long): Shown {
        val t = ms - startMs
        val length = min(motionMs, durationMs / 2).coerceAtLeast(1)
        val a = looped(poseAt(ms), t)
        val (b, typedIn) = moved(enter, a, (t.toFloat() / length).coerceIn(0f, 1f))
        val (c, typedOut) = moved(exit, b, ((durationMs - t).toFloat() / length).coerceIn(0f, 1f))
        return Shown(c, min(typedIn, typedOut))
    }

    /** [p] goes from 0 (away) to 1 (in place). */
    private fun moved(m: Motion, pose: Pose, p: Float): Pair<Pose, Float> {
        if (p >= 1f) return pose to 1f
        val soft = (1 - p).pow(3)
        val quickFade = pose.alpha * min(1f, p * 2.5f)
        return when (m) {
            Motion.NONE -> pose
            Motion.FADE -> pose.copy(alpha = pose.alpha * p)
            Motion.FROM_LEFT -> pose.copy(x = pose.x - soft)
            Motion.FROM_RIGHT -> pose.copy(x = pose.x + soft)
            Motion.FROM_TOP -> pose.copy(y = pose.y - soft)
            Motion.FROM_BOTTOM -> pose.copy(y = pose.y + soft)
            Motion.ZOOM -> pose.copy(scale = pose.scale * (1 - soft), alpha = quickFade)
            Motion.POP -> pose.copy(scale = pose.scale * max(0f, 1 + 2.7f * (p - 1).pow(3) + 1.7f * (p - 1).pow(2)), alpha = quickFade)
            Motion.DROP -> pose.copy(y = pose.y - (1 - Curve.bounce(p)))
            Motion.SPIN -> pose.copy(rotation = pose.rotation - soft * 180, scale = pose.scale * (1 - soft), alpha = quickFade)
            Motion.TYPE -> return pose to p
        } to 1f
    }

    private fun looped(p: Pose, t: Long): Pose {
        fun wave(period: Float) = sin(2 * PI * t / period).toFloat()
        return when (loop) {
            Loop.NONE -> p
            Loop.PULSE -> p.copy(scale = p.scale * (1 + 0.07f * wave(900f)))
            Loop.FLOAT -> p.copy(y = p.y + 0.015f * wave(2500f))
            Loop.SWING -> p.copy(rotation = p.rotation + 7 * wave(1500f))
            Loop.SHAKE -> p.copy(x = p.x + 0.006f * wave(110f), y = p.y + 0.005f * wave(83f))
            Loop.BLINK -> p.copy(alpha = p.alpha * (0.6f + 0.4f * wave(800f)))
            Loop.ROTATE -> p.copy(rotation = p.rotation + t % 4000 * 360f / 4000)
        }
    }

    companion object {
        const val MIN_MS = 200L
    }
}
