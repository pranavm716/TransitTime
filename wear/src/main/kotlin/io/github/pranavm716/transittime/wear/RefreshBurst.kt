package io.github.pranavm716.transittime.wear

/**
 * Decides how each tile request is answered, so that refresh animations are never cut off.
 *
 * A tile can't report how far its animation has got, and any new layout replaces a running one. So
 * each refresh plays a short burst of fixed length, and other layouts are held until it has ended.
 * Nothing here is saved: if the app is killed, the burst still ends by itself.
 */
class RefreshBurst(private val clock: () -> Long) {

    sealed interface Answer {
        data object Animate : Answer
        data object Static : Answer
        data class Hold(val millis: Long) : Answer
    }

    private var playingStop: String? = null
    private var playingUntil = 0L
    private var playingFor = 0L
    private var animatedLast = false

    // Both map a stop ID to a time. The phone refreshes several stops at once, in any order.
    private val wanted = HashMap<String, Long>()
    private val refreshing = HashMap<String, Long>()

    /** The user started a refresh on the watch. Taps during a burst join it. */
    @Synchronized
    fun onTap(stopId: String) {
        refreshing[stopId] = clock()
        if (!isPlaying(stopId)) want(stopId)
    }

    /** The user switched Go Mode on, which changes the icon, so it always gets its own burst. */
    @Synchronized
    fun onIconChange(stopId: String) {
        refreshing[stopId] = clock()
        want(stopId)
    }

    /** The phone reports that it started a refresh, which may be the one tapped here. */
    @Synchronized
    fun onRefreshStarted(stopId: String) {
        if (!isRefreshing(stopId)) want(stopId)
        refreshing[stopId] = clock()
    }

    /** The phone sent a result. Animates only if it is new and its start was never reported. */
    @Synchronized
    fun onResult(stopId: String, isNewData: Boolean) {
        if (isNewData && !isRefreshing(stopId)) want(stopId)
        refreshing.remove(stopId)
    }

    /** The refresh never reached the phone, so the next one must not be mistaken for it. */
    @Synchronized
    fun onFailed(stopId: String) {
        refreshing.remove(stopId)
    }

    /** Ask again after a [Answer.Hold]: another burst may have been requested in the meantime. */
    @Synchronized
    fun answer(stopId: String, burstMs: Long): Answer =
        decide(stopId, burstMs).also { animatedLast = it is Answer.Animate }

    /** Whether nothing has been asked for since the last burst, so nothing will replace it. */
    @Synchronized
    fun needsRest() = animatedLast

    private fun decide(stopId: String, burstMs: Long): Answer {
        val now = clock()
        if (isPlaying(stopId)) return Answer.Hold(playingUntil - now)
        val wantedAt = wanted.remove(stopId)
        if (wantedAt == null || now - wantedAt > WANTED_FOR_MS || burstMs <= 0L) {
            return Answer.Static
        }
        playingStop = stopId
        playingFor = burstMs + MARGIN_MS
        playingUntil = now + playingFor
        return Answer.Animate
    }

    /**
     * An animated layout was just sent, so its burst starts now. Building one takes a while when
     * the app has only just been started.
     */
    @Synchronized
    fun onLayoutSent(stopId: String) {
        if (playingStop == stopId) playingUntil = clock() + playingFor
    }

    /** The watch asks for images it hasn't loaded yet, and can't show the layout before it has. */
    @Synchronized
    fun onImagesSent() {
        if (clock() < playingUntil) playingUntil = clock() + playingFor
    }

    private fun want(stopId: String) {
        wanted[stopId] = clock()
    }

    private fun isPlaying(stopId: String) = playingStop == stopId && clock() < playingUntil

    private fun isRefreshing(stopId: String) =
        refreshing[stopId]?.let { clock() - it < REFRESH_TIMEOUT_MS } ?: false

    companion object {
        /** Covers the delay between sending a layout and it appearing on screen. */
        const val MARGIN_MS = 150L

        /** Tiles that are off screen are only requested later, when the burst would be stale. */
        const val WANTED_FOR_MS = 3_000L

        const val REFRESH_TIMEOUT_MS = 15_000L
    }
}
