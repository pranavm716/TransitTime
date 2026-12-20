package io.github.pranavm716.transittime.widget

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * The only thing that draws widgets or plays their refresh animation.
 *
 * A cycle is one spin of the refresh icon or one pulse of the Go Mode dot. [play] asks the home
 * screen to play exactly one, so a cycle that has started always finishes. Each widget has at most
 * one loop: overlapping refreshes join it, and it stops at the end of a cycle once all have ended.
 * If Go Mode changes the icon during a cycle, the new icon gets a cycle of its own before stopping.
 *
 * Every drawing other than [play] must be a full redraw through this class. The system keeps the
 * last cycle message with the widget and would replay it on the next partial update.
 */
class RefreshAnimator(
    private val scope: CoroutineScope,
    private val isPulse: (widgetId: Int) -> Boolean,
    private val play: suspend (widgetId: Int, pulse: Boolean) -> Unit,
    private val render: suspend (widgetId: Int, pulse: Boolean) -> Unit,
) {
    private class Track(var refreshes: Int) {
        var waiters = mutableListOf<CompletableDeferred<Unit>>()
    }

    private val tracks = HashMap<Int, Track>() // guarded by itself
    private val shownPulse = ConcurrentHashMap<Int, Boolean>()
    private val drawLocks = ConcurrentHashMap<Int, Mutex>()

    /** Starts animating, or joins the animation already running. Pair each call with [end]. */
    fun begin(widgetId: Int) {
        synchronized(tracks) {
            val running = tracks[widgetId]
            if (running != null) {
                running.refreshes++
                return
            }
            start(widgetId, refreshes = 1)
        }
    }

    /** Completes once the current cycle has finished and the widget shows the latest data. */
    fun end(widgetId: Int): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        synchronized(tracks) {
            val track = tracks[widgetId]
            if (track == null) {
                done.complete(Unit)
            } else {
                track.refreshes = (track.refreshes - 1).coerceAtLeast(0)
                track.waiters.add(done)
            }
        }
        return done
    }

    /** Immediate feedback for a tap. The refresh it triggers joins in when it starts. */
    fun playOnce(widgetId: Int) {
        synchronized(tracks) {
            if (widgetId !in tracks) start(widgetId, refreshes = 0)
        }
    }

    private fun start(widgetId: Int, refreshes: Int) {
        val track = Track(refreshes)
        tracks[widgetId] = track
        scope.launch { run(widgetId, track) }
    }

    /** Redraws now. Mid-cycle it keeps the icon that is moving, so the cycle isn't disturbed. */
    suspend fun redraw(widgetId: Int) {
        val animating = synchronized(tracks) { widgetId in tracks }
        val shown = shownPulse[widgetId]
        draw(widgetId, if (animating && shown != null) shown else isPulse(widgetId))
    }

    private suspend fun run(widgetId: Int, track: Track) {
        while (true) {
            val pulse = isPulse(widgetId)
            if (shownPulse[widgetId] != pulse) draw(widgetId, pulse)
            guarded { lock(widgetId).withLock { play(widgetId, pulse) } }
            delay(PERIOD_MS)

            // Redraw only when there is something to show: it delays the next cycle a little.
            val finished: List<CompletableDeferred<Unit>>
            val stopping: Boolean
            synchronized(tracks) {
                finished = track.waiters
                track.waiters = mutableListOf()
                stopping = track.refreshes == 0
            }
            if (stopping || finished.isNotEmpty()) {
                draw(widgetId, isPulse(widgetId))
                finished.forEach { it.complete(Unit) }
            }
            val iconChanged = isPulse(widgetId) != pulse
            synchronized(tracks) {
                if (track.refreshes == 0 && track.waiters.isEmpty() && !iconChanged) {
                    tracks.remove(widgetId)
                    return
                }
            }
        }
    }

    private suspend fun draw(widgetId: Int, pulse: Boolean) = guarded {
        lock(widgetId).withLock {
            render(widgetId, pulse)
            shownPulse[widgetId] = pulse
        }
    }

    /** One failed drawing must not leave a widget without a loop that can finish. */
    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun lock(widgetId: Int): Mutex =
        drawLocks[widgetId] ?: Mutex().let { drawLocks.putIfAbsent(widgetId, it) ?: it }

    companion object {
        /** Length of one cycle, as set in res/anim/refresh_spin.xml and refresh_pulse.xml. */
        const val CYCLE_MS = 480L

        /** Cycles are sent slightly further apart, so a late message never cuts the previous one. */
        const val PERIOD_MS = CYCLE_MS + 20L
    }
}
