package io.github.pranavm716.transittime.wear

import io.github.pranavm716.transittime.wear.RefreshBurst.Answer
import io.github.pranavm716.transittime.wear.RefreshBurst.Companion.MARGIN_MS
import io.github.pranavm716.transittime.wear.RefreshBurst.Companion.REFRESH_TIMEOUT_MS
import io.github.pranavm716.transittime.wear.RefreshBurst.Companion.WANTED_FOR_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshBurstTest {
    private var now = 1_000L
    private val burst = RefreshBurst { now }

    private fun answer(stop: String = STOP) = burst.answer(stop, BURST)

    @Test
    fun `a tap animates once, then other requests wait for the icon to rest`() {
        burst.onTap(STOP)
        assertEquals(Answer.Animate, answer())
        now += 420
        assertEquals(Answer.Hold(BURST + MARGIN_MS - 420), answer())
        now += BURST + MARGIN_MS - 420
        assertEquals(Answer.Static, answer())
    }

    @Test
    fun `a burst counts from when its layout was sent, however long that took`() {
        burst.onTap(STOP)
        assertEquals(Answer.Animate, answer())
        now += 2_000
        burst.onLayoutSent(STOP)
        now += BURST
        assertEquals(Answer.Hold(MARGIN_MS), answer())
        now += MARGIN_MS
        assertEquals(Answer.Static, answer())
    }

    @Test
    fun `loading images restarts a burst but never holds up a resting tile`() {
        burst.onImagesSent()
        assertEquals(Answer.Static, answer())
        burst.onTap(STOP)
        answer()
        burst.onLayoutSent(STOP)
        now += 300
        burst.onImagesSent()
        assertEquals(Answer.Hold(BURST + MARGIN_MS), answer())
    }

    @Test
    fun `an animated layout needs replacing only if no other request followed it`() {
        burst.onTap(STOP)
        answer()
        assertTrue(burst.needsRest())
        answer()
        assertFalse(burst.needsRest())
    }

    @Test
    fun `the phone confirming a tapped refresh does not animate it twice`() {
        burst.onTap(STOP)
        answer()
        now += BURST + MARGIN_MS
        burst.onRefreshStarted(STOP)
        assertEquals(Answer.Static, answer())
        burst.onResult(STOP, isNewData = true)
        assertEquals(Answer.Static, answer())
    }

    @Test
    fun `a background refresh animates when it starts and not when it ends`() {
        burst.onRefreshStarted(STOP)
        assertEquals(Answer.Animate, answer())
        now += 5_000
        burst.onResult(STOP, isNewData = true)
        assertEquals(Answer.Static, answer())
    }

    @Test
    fun `refreshing several stops animates whichever one is showing`() {
        burst.onRefreshStarted(STOP)
        burst.onRefreshStarted("other")
        burst.onResult("other", isNewData = true)
        burst.onResult("third", isNewData = true)
        assertEquals(Answer.Animate, answer())
    }

    @Test
    fun `each refresh gets its own burst`() {
        repeat(3) {
            burst.onRefreshStarted(STOP)
            assertEquals(Answer.Animate, answer())
            now += 2_000
            burst.onResult(STOP, isNewData = true)
            now += 18_000
        }
    }

    @Test
    fun `new data still animates if the start was never seen`() {
        burst.onResult(STOP, isNewData = true)
        assertEquals(Answer.Animate, answer())
    }

    @Test
    fun `a push without new data does not animate`() {
        burst.onResult(STOP, isNewData = false)
        assertEquals(Answer.Static, answer())
    }

    @Test
    fun `tapping during a burst joins it, tapping after it animates again`() {
        burst.onTap(STOP)
        answer()
        now += 300
        burst.onTap(STOP)
        now += BURST
        assertEquals(Answer.Static, answer())
        burst.onTap(STOP)
        assertEquals(Answer.Animate, answer())
    }

    @Test
    fun `switching the icon mid-burst waits, then plays with the new icon`() {
        burst.onTap(STOP)
        answer()
        now += 300
        burst.onIconChange(STOP)
        val hold = answer() as Answer.Hold
        now += hold.millis
        assertEquals(Answer.Animate, answer())
    }

    @Test
    fun `changing stops is never held up by the other stop's burst`() {
        burst.onTap(STOP)
        answer()
        now += 100
        assertEquals(Answer.Static, answer("other"))
    }

    @Test
    fun `a tile opened long after a refresh does not animate`() {
        burst.onRefreshStarted(STOP)
        now += WANTED_FOR_MS + 1
        assertEquals(Answer.Static, answer())
    }

    @Test
    fun `a lost or failed refresh does not swallow the next one`() {
        burst.onTap(STOP)
        answer()
        burst.onFailed(STOP)
        now += 2_000
        burst.onRefreshStarted(STOP)
        assertEquals(Answer.Animate, answer())

        now += REFRESH_TIMEOUT_MS
        burst.onRefreshStarted(STOP)
        assertEquals(Answer.Animate, answer())
    }

    @Test
    fun `with animations turned off nothing animates or waits`() {
        burst.onTap(STOP)
        assertEquals(Answer.Static, burst.answer(STOP, burstMs = 0))
        assertEquals(Answer.Static, burst.answer(STOP, burstMs = 0))
    }

    private companion object {
        const val STOP = "EMBR"
        const val BURST = 960L
    }
}
