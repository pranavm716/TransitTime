package io.github.pranavm716.transittime.widget

import io.github.pranavm716.transittime.widget.RefreshAnimator.Companion.PERIOD_MS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RefreshAnimatorTest {
    private var pulse = false
    private var renderFails = false
    private var renderTakes = 0L
    private val plays = mutableListOf<Pair<Long, Boolean>>()
    private val renders = mutableListOf<Pair<Long, Boolean>>()

    /** Draws once first, so later renders in the log belong to the scenario. */
    private suspend fun TestScope.drawn(): RefreshAnimator {
        val animator = RefreshAnimator(
            scope = this,
            isPulse = { pulse },
            play = { _, p -> plays += currentTime to p },
            render = { _, p ->
                delay(renderTakes)
                renders += currentTime to p
                if (renderFails) error("render failed")
            },
        )
        animator.redraw(ID)
        renders.clear()
        return animator
    }

    private fun playTimes() = plays.map { it.first }

    @Test
    fun `an instant refresh still plays one full cycle before new data shows`() = runTest {
        val a = drawn()
        a.begin(ID)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L), playTimes())
        assertEquals(listOf(PERIOD_MS to false), renders)
    }

    @Test
    fun `data arriving mid-cycle waits for that cycle to finish`() = runTest {
        val a = drawn()
        a.begin(ID)
        advanceTimeBy(1234)
        val done = a.end(ID)
        runCurrent()
        assertFalse(done.isCompleted)
        advanceUntilIdle()
        assertTrue(done.isCompleted)
        assertEquals(listOf(0L, PERIOD_MS, 2 * PERIOD_MS), playTimes())
        assertEquals(listOf(3 * PERIOD_MS to false), renders)
    }

    @Test
    fun `taps during a refresh join it without speeding it up`() = runTest {
        val a = drawn()
        a.begin(ID)
        repeat(5) {
            advanceTimeBy(130)
            a.playOnce(ID)
        }
        advanceTimeBy(1000)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L, 1L, 2L, 3L).map { it * PERIOD_MS }, playTimes())
    }

    @Test
    fun `a tap starts at once and the refresh that follows joins it`() = runTest {
        val a = drawn()
        a.playOnce(ID)
        advanceTimeBy(200)
        a.begin(ID)
        advanceTimeBy(900)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L, PERIOD_MS, 2 * PERIOD_MS), playTimes())
    }

    @Test
    fun `taps add no pause between cycles, however slow drawing is`() = runTest {
        val a = drawn()
        renderTakes = 100
        a.playOnce(ID)
        advanceTimeBy(50)
        a.begin(ID)
        advanceTimeBy(600)
        a.playOnce(ID)
        advanceTimeBy(600)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L, PERIOD_MS, 2 * PERIOD_MS), playTimes())
        assertEquals(1, renders.size)
    }

    @Test
    fun `overlapping refreshes share one loop until the last one ends`() = runTest {
        val a = drawn()
        a.begin(ID)
        advanceTimeBy(100)
        a.begin(ID)
        advanceTimeBy(600)
        val first = a.end(ID)
        advanceTimeBy(400)
        assertTrue("first result shows at the next cycle boundary", first.isCompleted)
        advanceTimeBy(700)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L, 1L, 2L, 3L).map { it * PERIOD_MS }, playTimes())
        assertEquals(listOf(2 * PERIOD_MS, 4 * PERIOD_MS), renders.map { it.first })
    }

    @Test
    fun `the icon changes between cycles, never during one`() = runTest {
        val a = drawn()
        a.begin(ID)
        advanceTimeBy(250)
        pulse = true
        a.redraw(ID)
        assertEquals("a mid-cycle redraw keeps the spinning icon", listOf(250L to false), renders)
        advanceTimeBy(500)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L to false, PERIOD_MS to true), plays)
        assertEquals(
            listOf(250L to false, PERIOD_MS to true, 2 * PERIOD_MS to true),
            renders
        )
    }

    @Test
    fun `Go Mode switched on mid-spin still pulses when its fetch ends within that spin`() = runTest {
        val a = drawn()
        a.playOnce(ID)
        advanceTimeBy(250)
        pulse = true
        a.playOnce(ID)
        a.begin(ID)
        advanceTimeBy(100)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L to false, PERIOD_MS to true), plays)
    }

    @Test
    fun `nothing plays once a refresh has settled, and the next one starts clean`() = runTest {
        val a = drawn()
        a.playOnce(ID)
        advanceUntilIdle()
        advanceTimeBy(60_000)
        a.redraw(ID)
        assertEquals(1, plays.size)
        val start = currentTime
        a.playOnce(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L, start), playTimes())
    }

    @Test
    fun `a refresh starting while the last one settles keeps one steady loop`() = runTest {
        val a = drawn()
        renderTakes = 50
        a.playOnce(ID)
        advanceTimeBy(PERIOD_MS + 20)
        a.begin(ID)
        advanceTimeBy(100)
        a.end(ID)
        advanceUntilIdle()
        assertEquals(listOf(0L, PERIOD_MS + 50), playTimes())
        assertEquals(2, renders.size)
    }

    @Test
    fun `a failed drawing does not leave the animation stuck`() = runTest {
        val a = drawn()
        renderFails = true
        a.begin(ID)
        advanceTimeBy(100)
        val done = a.end(ID)
        advanceUntilIdle()
        assertTrue(done.isCompleted)
        assertEquals(1, plays.size)
    }

    @Test
    fun `a cancelled refresh that ends in finally stops the animation`() = runTest {
        val a = drawn()
        val job = launch {
            a.begin(ID)
            try {
                delay(60_000)
            } finally {
                a.end(ID)
            }
        }
        advanceTimeBy(700)
        job.cancel()
        advanceUntilIdle()
        assertEquals(listOf(0L, PERIOD_MS), playTimes())
        assertEquals(1, renders.size)
    }

    private companion object {
        const val ID = 7
    }
}
