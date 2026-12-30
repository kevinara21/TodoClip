package com.example.universalmediainstaller.editor

import android.os.Handler
import android.os.Looper
import com.example.universalmediainstaller.core.AppLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Prepares the effects of the preview on a thread of its own, one item at a time, so the screen
 * never waits. Changes that arrive meanwhile are not queued: when it finishes, only the newest counts.
 * Everything is called from the main thread, [onReady] included.
 */
class EffectsWorker(private val onReady: () -> Unit) {
    private val thread = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }
    private val main = Handler(Looper.getMainLooper())
    /** Only for the thread. */
    private val renderer = LayerRenderer()
    private val ready = HashMap<Long, LayerRenderer.Ready>()
    private val busy = HashSet<Long>()
    private val failed = HashMap<Long, List<Any?>>()

    fun isBusy(id: Long) = id in busy

    /** The latest result for [id], maybe not the one for [key] yet. [make] takes what it needs now and returns the work. */
    fun get(id: Long, key: List<Any?>, make: () -> (LayerRenderer) -> LayerRenderer.Ready): LayerRenderer.Ready? {
        val last = ready[id]
        if (last?.key == key || id in busy || failed[id] == key) return last
        busy += id
        val work = make()
        thread.execute {
            // Running out of memory must not close the editor either.
            val result = runCatching { work(renderer) }
            main.post {
                busy -= id
                result.onSuccess { ready.put(id, it)?.bitmap?.recycle() }.onFailure {
                    failed[id] = key
                    AppLog.log(AppLog.Level.WARN, "No se pudo previsualizar un efecto: $it")
                }
                onReady()
            }
        }
        return last
    }

    /** Forgets the results of every other item. */
    fun keepOnly(ids: Set<Long>) {
        if (ready.isEmpty()) return
        ready.keys.filter { it !in ids }.forEach { ready.remove(it)?.bitmap?.recycle() }
    }
}
