package io.github.pranavm716.transittime.wear

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import io.github.pranavm716.transittime.data.model.Agency
import io.github.pranavm716.transittime.model.TileSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

class TransitTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest
    ): ListenableFuture<TileBuilders.Tile> = CallbackToFutureAdapter.getFuture { completer ->
        TileActions.scope.launch {
            try {
                tileRequestInternal(requestParams) { completer.set(it) }
            } catch (e: Exception) {
                completer.setException(e)
            }
        }
        "onTileRequest"
    }

    private suspend fun tileRequestInternal(
        requestParams: RequestBuilders.TileRequest,
        reply: (TileBuilders.Tile) -> Unit
    ) {
        val cache = WearLocalCache(this)
        // Use cache directly — WearDataListenerService keeps it fresh whenever the phone pushes
        // new data. Only fall back to the Data Layer if the cache is empty (first launch).
        val stopIds = cache.getStopIds().ifEmpty {
            WearDataLayerReader.readStopIds(this, cache)
        }
        val lastClickableId = requestParams.currentState.lastClickableId
        val savedIndex = cache.getCurrentIndex().coerceIn(0, (stopIds.size - 1).coerceAtLeast(0))
        // Resolve by stop ID so the watch stays on the same stop when the list changes.
        val savedStopId = cache.getCurrentStopId()
        val currentIndex = savedStopId?.let { stopIds.indexOf(it) }?.takeIf { it >= 0 } ?: savedIndex
        cache.saveCurrentIndex(currentIndex)
        val stopId = stopIds.getOrNull(currentIndex)
        stopId?.let { cache.saveCurrentStopId(it) }

        val action = when (lastClickableId) {
            "refresh" -> TileActions.REFRESH
            "go_mode" -> TileActions.TOGGLE_GO_MODE
            else -> null
        }
        if (action != null && stopId != null) {
            TileActions.apply(action, stopId, cache)
            // Separate from this reply, so a slow connection to the phone never delays it.
            TileActions.scope.launch {
                TileActions.sendToPhone(applicationContext, action, stopId)
            }
        }

        // Same cache-first logic: skip the Data Layer IPC if the snapshot is already cached.
        val uncached: TileSnapshot? = if (stopId != null && cache.getSnapshot(stopId) == null) {
            WearDataLayerReader.readSnapshot(this, stopId, cache)
        } else null

        val burst = TileActions.burst
        val burstMs = TransitTileRenderer.burstMillis(this)
        while (true) {
            val answer = TileActions.replyLock.withLock {
                burst.answer(stopId.orEmpty(), burstMs).also {
                    if (it !is RefreshBurst.Answer.Hold) {
                        val animate = it is RefreshBurst.Answer.Animate
                        val snapshot = stopId?.let(cache::getSnapshot) ?: uncached
                        reply(buildTile(requestParams, cache, stopIds, stopId, snapshot, animate))
                        if (animate) burst.onLayoutSent(stopId.orEmpty())
                    }
                }
            }
            when (answer) {
                is RefreshBurst.Answer.Hold -> delay(answer.millis)
                RefreshBurst.Answer.Static -> return
                RefreshBurst.Answer.Animate -> break
            }
        }

        // Replace the animated layout once it has played, or the watch could replay it when the
        // user next swipes to this tile. Skipped if another layout is on its way: the watch limits
        // how often tiles update, and a tap can get lost while an update is waiting.
        delay(burstMs + RefreshBurst.MARGIN_MS)
        if (burst.needsRest()) {
            getUpdater(applicationContext).requestUpdate(TransitTileService::class.java)
        }
    }

    private fun buildTile(
        requestParams: RequestBuilders.TileRequest,
        cache: WearLocalCache,
        stopIds: List<String>,
        stopId: String?,
        snapshot: TileSnapshot?,
        animate: Boolean
    ): TileBuilders.Tile {
        val effectiveSnapshot = snapshot ?: TileSnapshot(
            stopId = stopId ?: "",
            stopName = if (stopIds.isEmpty()) "No stops configured" else "Loading…",
            agency = Agency.BART,
            fetchedAt = 0L,
            errorLabel = null,
            goModeActive = false,
            goModeExpiresAt = 0L,
            rows = emptyList()
        )
        return TransitTileRenderer.renderTile(
            context = this,
            deviceConfiguration = requestParams.deviceConfiguration,
            snapshot = effectiveSnapshot,
            totalStops = stopIds.size,
            animate = animate,
            goModeActive = cache.getLocalGoModeOverride() ?: effectiveSnapshot.goModeActive
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<androidx.wear.tiles.ResourceBuilders.Resources> =
        CallbackToFutureAdapter.getFuture { completer ->
            TileActions.burst.onImagesSent()
            completer.set(
                androidx.wear.tiles.ResourceBuilders.Resources.Builder()
                    .setVersion(TransitTileRenderer.RESOURCES_VERSION)
                    .addIdToImageMapping("ic_bart", androidRes(R.drawable.ic_bart))
                    .addIdToImageMapping("ic_muni", androidRes(R.drawable.ic_muni))
                    .addIdToImageMapping("ic_caltrain", androidRes(R.drawable.ic_caltrain))
                    .addIdToImageMapping("ic_refresh", androidRes(R.drawable.ic_refresh))
                    .addIdToImageMapping("ic_go_mode_dot", androidRes(R.drawable.ic_go_mode_dot))
                    .build()
            )
            "onResourcesRequest"
        }

    private fun androidRes(resId: Int): androidx.wear.tiles.ResourceBuilders.ImageResource =
        androidx.wear.tiles.ResourceBuilders.ImageResource.Builder()
            .setAndroidResourceByResId(
                androidx.wear.tiles.ResourceBuilders.AndroidImageResourceByResId.Builder()
                    .setResourceId(resId)
                    .build()
            )
            .build()
}
