package com.example.universalmediainstaller.editor

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/** Where something is. [x] and [y] are its centre, from 0 to 1 of the frame. */
data class Pose(val x: Float = 0.5f, val y: Float = 0.5f, val scale: Float = 1f, val rotation: Float = 0f, val alpha: Float = 1f, val fx: Fx = Fx.NONE)

/** This pose with the change there is between [from] and [to]. */
private fun Pose.changedLike(from: Pose, to: Pose) = Pose(
    x + to.x - from.x, y + to.y - from.y,
    // In proportion, so what grows during the animation still grows as much.
    if (from.scale > 0.01f) scale * (to.scale / from.scale) else max(0f, scale + to.scale - from.scale),
    rotation + to.rotation - from.rotation, (alpha + to.alpha - from.alpha).coerceIn(0f, 1f),
    if (from.fx == to.fx) fx else Fx(
        (fx.blur + to.fx.blur - from.fx.blur).coerceIn(0f, 1f), (fx.glow + to.fx.glow - from.fx.glow).coerceIn(0f, 1f),
        (fx.brightness + to.fx.brightness - from.fx.brightness).coerceIn(-1f, 1f),
        (fx.contrast + to.fx.contrast - from.fx.contrast).coerceIn(-1f, 1f),
        (fx.saturation + to.fx.saturation - from.fx.saturation).coerceIn(-1f, 1f)
    )
)

/**
 * How a value goes from one keyframe to the next: a Bézier from (0,0) to (1,1) with two control
 * points, or one of the formulas a Bézier cannot follow.
 */
data class Curve(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val shape: Shape = Shape.BEZIER) {
    enum class Shape { BEZIER, BOUNCE, ELASTIC }

    /** Progress (it may go past 0 and 1) at [t] from 0 to 1. */
    fun at(t: Float): Float = when {
        t <= 0f -> 0f
        t >= 1f -> 1f
        shape == Shape.BOUNCE -> bounce(t)
        shape == Shape.ELASTIC -> 1 + 2f.pow(-10 * t) * sin((t * 10 - 0.75f) * (2 * PI / 3)).toFloat()
        else -> {
            // x grows with the parameter, so halving always finds it.
            var lo = 0f
            var hi = 1f
            repeat(22) {
                val mid = (lo + hi) / 2
                if (bezier(mid, x1, x2) < t) lo = mid else hi = mid
            }
            bezier((lo + hi) / 2, y1, y2)
        }
    }

    private fun bezier(u: Float, a: Float, b: Float) = 3 * (1 - u) * (1 - u) * u * a + 3 * (1 - u) * u * u * b + u * u * u

    companion object {
        val SMOOTH = Curve(0.42f, 0f, 0.58f, 1f)
        val PRESETS = listOf(
            "Suave" to SMOOTH,
            "Lineal" to Curve(0.33f, 0.33f, 0.67f, 0.67f),
            "Entrada suave" to Curve(0.6f, 0f, 0.9f, 0.6f),
            "Salida suave" to Curve(0.1f, 0.4f, 0.4f, 1f),
            "Pronunciada" to Curve(0.85f, 0f, 0.15f, 1f),
            "Sobrepaso" to Curve(0.34f, 1.45f, 0.64f, 1f),
            "Anticipación" to Curve(0.36f, 0f, 0.66f, -0.45f),
            "Rebote" to Curve(0f, 0f, 1f, 1f, Shape.BOUNCE),
            "Elástica" to Curve(0f, 0f, 1f, 1f, Shape.ELASTIC)
        )

        fun bounce(t: Float): Float {
            val n = 7.5625f
            return when {
                t < 1 / 2.75f -> n * t * t
                t < 2 / 2.75f -> n * (t - 1.5f / 2.75f).pow(2) + 0.75f
                t < 2.5f / 2.75f -> n * (t - 2.25f / 2.75f).pow(2) + 0.9375f
                else -> n * (t - 2.625f / 2.75f).pow(2) + 0.984375f
            }
        }
    }
}

/** A pose at [atMs] of its owner's own time, and the [curve] from here to the next one. */
data class PoseKey(val atMs: Long, val pose: Pose, val curve: Curve = Curve.SMOOTH)

/** Something with a pose that can change over time: a layer or a video clip. */
interface Posed<T> {
    val base: Pose
    /** Sorted by time. When there are any, they replace [base]. */
    val keys: List<PoseKey>
    val mask: Mask?

    /** Turns a moment of the timeline into the time [keys] use. */
    fun local(ms: Long): Long
    fun withMotion(base: Pose, keys: List<PoseKey>): T

    /** The pose set by the user at [ms] of the timeline. */
    fun poseAt(ms: Long): Pose {
        if (keys.isEmpty()) return base
        val t = local(ms)
        val next = keys.indexOfFirst { it.atMs > t }
        if (next == 0) return keys.first().pose
        if (next < 0) return keys.last().pose
        val a = keys[next - 1]
        val b = keys[next]
        val f = a.curve.at((t - a.atMs).toFloat() / (b.atMs - a.atMs))
        fun mix(p: Float, q: Float) = p + (q - p) * f
        return Pose(
            mix(a.pose.x, b.pose.x), mix(a.pose.y, b.pose.y), max(0f, mix(a.pose.scale, b.pose.scale)),
            mix(a.pose.rotation, b.pose.rotation), mix(a.pose.alpha, b.pose.alpha).coerceIn(0f, 1f), Fx.mix(a.pose.fx, b.pose.fx, f)
        )
    }

    fun keyNear(ms: Long) = keys.filter { abs(it.atMs - local(ms)) <= KEY_REACH_MS }.minByOrNull { abs(it.atMs - local(ms)) }

    /**
     * Shows [pose] at [ms] without ever adding a keyframe. On a keyframe, only that one changes;
     * between them, the whole animation moves by the same amount.
     */
    fun withPose(ms: Long, pose: Pose): T {
        if (keys.isEmpty()) return withMotion(pose, keys)
        if (keyNear(ms) != null) return withKey(ms, pose)
        val now = poseAt(ms)
        return withMotion(base, keys.map { it.copy(pose = it.pose.changedLike(now, pose)) })
    }

    fun withKey(ms: Long, pose: Pose = poseAt(ms)): T {
        val near = keyNear(ms)
        val at = near?.atMs ?: local(ms)
        val curve = near?.curve ?: keys.lastOrNull { it.atMs <= at }?.curve ?: Curve.SMOOTH
        return withMotion(base, (keys.filter { it !== near } + PoseKey(at, pose, curve)).sortedBy { it.atMs })
    }

    fun withoutKey(ms: Long): T {
        val near = keyNear(ms)
        val rest = keys.filter { it !== near }
        return withMotion(if (near != null && rest.isEmpty()) near.pose else base, rest)
    }

    /** The keyframe that starts the stretch at [ms]; null when there is no stretch between two keyframes there. */
    fun stretchAt(ms: Long): PoseKey? {
        if (keys.size < 2) return null
        val t = local(ms)
        if (t < keys.first().atMs - KEY_REACH_MS || t > keys.last().atMs + KEY_REACH_MS) return null
        return keys.dropLast(1).lastOrNull { it.atMs <= t } ?: keys.first()
    }

    /** Sets the curve of the stretch that starts at [from], or of all of them. */
    fun withCurve(from: PoseKey, curve: Curve, everywhere: Boolean): T =
        withMotion(base, keys.map { if (everywhere || it.atMs == from.atMs) it.copy(curve = curve) else it })
}

/** Less than half a picture at 60 per second, so the next picture can have its own keyframe. */
const val KEY_REACH_MS = 8L
