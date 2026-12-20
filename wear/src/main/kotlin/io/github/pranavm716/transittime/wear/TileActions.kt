package io.github.pranavm716.transittime.wear

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.tasks.await

/** Refresh and Go Mode taps, shared by the tile and [ActionActivity]. */
object TileActions {
    const val REFRESH = "/action/refresh"
    const val TOGGLE_GO_MODE = "/action/go_mode_toggle"

    /** Outlives the tile service, which the system may destroy while an answer is being held. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val burst = RefreshBurst(SystemClock::elapsedRealtime)

    /**
     * Tile replies are built and sent one at a time. Otherwise a resting layout that was slow to
     * build could arrive after an animated one and cut it off.
     */
    val replyLock = Mutex()

    /**
     * Updates local state so that the tile can respond at once. Follow it with [sendToPhone], which
     * can be slow and so must not delay the tile.
     */
    fun apply(action: String, stopId: String, cache: WearLocalCache) {
        val goModeActive = cache.getLocalGoModeOverride()
            ?: cache.getSnapshot(stopId)?.goModeActive ?: false
        when (action) {
            // The Go Mode stop refreshes on its own schedule, so a tap doesn't refresh it.
            REFRESH -> if (!goModeActive) burst.onTap(stopId)
            TOGGLE_GO_MODE -> {
                cache.setLocalGoModeOverride(!goModeActive)
                if (!goModeActive) burst.onIconChange(stopId)
            }
        }
    }

    suspend fun sendToPhone(context: Context, action: String, stopId: String?) {
        val sent = try {
            val phone = Wearable.getNodeClient(context).connectedNodes.await().firstOrNull()
            if (phone != null) {
                val payload = if (action == TOGGLE_GO_MODE) stopId?.toByteArray() else null
                Wearable.getMessageClient(context).sendMessage(phone.id, action, payload).await()
            }
            phone != null
        } catch (e: Exception) {
            Log.e("TileActions", "Error sending $action to phone", e)
            false
        }
        if (sent) return

        Log.w("TileActions", "$action not sent: no phone connected")
        stopId?.let { burst.onFailed(it) }
        if (action == TOGGLE_GO_MODE) {
            // The phone never switched, so stop showing that it did.
            WearLocalCache(context).setLocalGoModeOverride(null)
            TileService.getUpdater(context).requestUpdate(TransitTileService::class.java)
        }
    }
}
