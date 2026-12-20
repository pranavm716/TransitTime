package io.github.pranavm716.transittime.wear

import android.util.Log
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.WearableListenerService
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class WearDataListenerService : WearableListenerService() {

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val cache = WearLocalCache(this)
        var shouldRefresh = false
        for (event in dataEvents) {
            val path = event.dataItem.uri.path ?: continue
            if (event.type == DataEvent.TYPE_CHANGED) {
                when {
                    path.startsWith("/tile_snapshot/") -> {
                        val stopId = path.substringAfter("/tile_snapshot/")
                        val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                        val isFetchResult = dataMap.getBoolean("isFetchResult", false)

                        val snapshotJson = dataMap.getString("snapshot")
                        if (snapshotJson != null) {
                            try {
                                val snapshot = com.google.gson.Gson().fromJson(
                                    snapshotJson,
                                    io.github.pranavm716.transittime.model.TileSnapshot::class.java
                                )
                                val pushedAt = dataMap.getLong("pushedAt")
                                val previousFetch = cache.getSnapshot(stopId)?.fetchedAt ?: 0L
                                cache.saveSnapshot(snapshot, pushedAt)
                                if (isFetchResult) {
                                    TileActions.burst.onResult(
                                        stopId, isNewData = snapshot.fetchedAt > previousFetch
                                    )
                                } else if (dataMap.getBoolean("isRefreshing", false)) {
                                    TileActions.burst.onRefreshStarted(stopId)
                                }
                                val localOverride = cache.getLocalGoModeOverride()
                                if (localOverride != null) {
                                    val currentStopId = cache.getCurrentStopId()
                                    if (stopId == currentStopId && localOverride == snapshot.goModeActive) {
                                        cache.setLocalGoModeOverride(null)
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e("WearDataListener", "Failed to parse/save snapshot", e)
                            }
                        }

                        shouldRefresh = true
                    }

                    path == "/tile_snapshot_index" -> {
                        val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                        val json = dataMap.getString("stopIds")
                        val pushedAt = dataMap.getLong("pushedAt")
                        if (json != null) {
                            try {
                                val type = object : TypeToken<List<String>>() {}.type
                                val stopIds: List<String> = Gson().fromJson(json, type) ?: emptyList()
                                cache.saveStopIds(stopIds, pushedAt)
                            } catch (e: Exception) {
                                Log.e("WearDataListener", "Failed to parse stop index", e)
                            }
                        }
                        shouldRefresh = true
                    }

                    path == "/focus_stop" -> {
                        val stopId = DataMapItem.fromDataItem(event.dataItem).dataMap.getString("stopId")
                        if (stopId != null) {
                            val stopIds = cache.getStopIds()
                            val index = stopIds.indexOf(stopId)
                            if (index >= 0) {
                                cache.saveCurrentIndex(index)
                                cache.saveCurrentStopId(stopId)
                            }
                            shouldRefresh = true
                        }
                    }
                }
            }
        }
        dataEvents.release()
        if (shouldRefresh) {
            TileService.getUpdater(this).requestUpdate(TransitTileService::class.java)
            GoModeNotificationService.update(this)
        }
    }
}
