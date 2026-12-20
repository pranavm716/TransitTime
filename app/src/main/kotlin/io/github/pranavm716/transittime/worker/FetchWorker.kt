package io.github.pranavm716.transittime.worker

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.pranavm716.transittime.GoModeManager
import io.github.pranavm716.transittime.data.db.TransitDatabase
import io.github.pranavm716.transittime.data.model.WidgetConfig
import io.github.pranavm716.transittime.service.GoModeNotificationService
import io.github.pranavm716.transittime.transit.AgencyRegistry
import io.github.pranavm716.transittime.transit.TransitError
import io.github.pranavm716.transittime.wear.TileSnapshotPusher
import io.github.pranavm716.transittime.wear.buildSnapshot
import io.github.pranavm716.transittime.widget.TransitWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitAll
import java.util.concurrent.TimeUnit

class FetchWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_GO_MODE_ONLY = "go_mode_only"
    }

    override suspend fun doWork(): Result {
        val db = TransitDatabase.getInstance(context)
        val departureDao = db.departureDao()
        val configDao = db.widgetConfigDao()

        val manager = AppWidgetManager.getInstance(context)
        val activeIds = manager.getAppWidgetIds(
            ComponentName(context, TransitWidget::class.java)
        ).toSet()

        val goModeManager = GoModeManager(context)

        val isGoModeOnly = inputData.getBoolean(KEY_GO_MODE_ONLY, false)
        val activeGoModeWidgetId = goModeManager.goModeWidgetId
        val isGoModeCurrentlyActive = goModeManager.isGoModeActive

        val pusher = TileSnapshotPusher(context)

        val allConfigs = configDao.getAllConfigs()

        // Resolve the stop that go mode is watching (null if inactive)
        val goModeStopId: String? = if (isGoModeCurrentlyActive) {
            allConfigs.find { it.widgetId == activeGoModeWidgetId }?.stopId
        } else null

        val now = System.currentTimeMillis()

        val staleConfigs = allConfigs.filter {
            it.widgetId !in activeIds &&
            it.lastFetchedAt > 0 &&
            (now - it.lastFetchedAt > 60000)
        }
        val clearedStopIds = mutableSetOf<String>()
        if (staleConfigs.isNotEmpty()) {
            val removedStopIds = staleConfigs.map { it.stopId }.toSet()
            val staleWidgetIds = staleConfigs.map { it.widgetId }.toSet()
            staleConfigs.forEach { configDao.deleteConfig(it.widgetId) }
            val survivingConfigs = allConfigs.filter { it.widgetId !in staleWidgetIds }
            removedStopIds.forEach { stopId ->
                val remaining = survivingConfigs.filter { it.stopId == stopId }
                if (remaining.isEmpty()) {
                    departureDao.deleteDeparturesForStop(stopId)
                    clearedStopIds.add(stopId)
                }
            }
        }

        val configs = configDao.getAllConfigs().let { all ->
            when {
                isGoModeOnly -> all.filter { it.stopId == goModeStopId }
                goModeStopId != null -> all.filter { it.stopId != goModeStopId }
                else -> all
            }
        }
        val fetchedAt = System.currentTimeMillis()

        for (stopId in clearedStopIds) {
            try {
                pusher.deleteSnapshot(stopId)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        if (configs.isEmpty()) {
            if (!isGoModeOnly) {
                try {
                    pusher.pushStopIndex(emptyList())
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            return Result.success()
        }

        // One config per stop ID for watch snapshots, preferring the Go Mode widget's config.
        fun getDeduplicatedConfigs(input: List<WidgetConfig>): List<WidgetConfig> {
            return input.groupBy { it.stopId }.map { (_, stopConfigs) ->
                stopConfigs.find { it.widgetId == activeGoModeWidgetId } ?: stopConfigs.first()
            }
        }

        // Animate exactly the widgets this run fetches. Each one finishes its current cycle and then
        // shows the new data, even if this run fails or is cancelled.
        val animator = TransitWidget.animator(context)
        val animating = configs.map { it.widgetId }.filter { it in activeIds }.toMutableSet()
        val settling = mutableListOf<Deferred<Unit>>()
        fun settle(widgetId: Int) {
            if (animating.remove(widgetId)) settling += animator.end(widgetId)
        }
        animating.forEach { animator.begin(it) }
        try {
            for (config in getDeduplicatedConfigs(configs)) {
                if (isStopped) break
                try {
                    val deps = departureDao.getDeparturesForStop(config.stopId)
                    val isGlobalActive = goModeManager.isGoModeActive
                    val isTarget = isGlobalActive && config.widgetId == activeGoModeWidgetId
                    val loading = buildSnapshot(
                        config = config,
                        departures = deps,
                        goModeActive = isTarget,
                        goModeExpiresAt = goModeManager.goModeExpiresAt,
                        isRefreshing = true,
                        goModeTarget = isTarget
                    )
                    pusher.pushSnapshot(loading)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            configs.groupBy { it.agency }.forEach { (agency, agencyConfigs) ->
                if (isStopped) return@forEach
                val handler = AgencyRegistry.get(agency)
                try {
                    handler.loadStaticData(context)
                    val stopIds = agencyConfigs.map { it.stopId }.toSet()
                    val result = handler.fetchDepartures(stopIds, fetchedAt)
                    val departuresByStop = result.departures.groupBy { it.stopId }

                    for (stopId in stopIds) {
                        if (isStopped) break
                        if (stopId in result.stopErrors) continue
                        val stopDepartures = departuresByStop[stopId] ?: emptyList()
                        val existing = departureDao.getDeparturesForStop(stopId)

                        if (stopDepartures.isEmpty()) {
                            if (existing.isNotEmpty()) {
                                departureDao.deleteDeparturesForStop(stopId)
                            }
                        } else {
                            val existingSignature = existing.map { it.id to it.departureTimestamp }.toSet()
                            val newSignature = stopDepartures.map { it.id to it.departureTimestamp }.toSet()
                            if (existingSignature != newSignature) {
                                departureDao.upsertDepartures(stopDepartures)
                                departureDao.deleteStaleRowsForStop(stopId, stopDepartures.map { it.id })
                            }
                        }
                    }

                    if (isStopped) return@forEach
                    val updatedConfigs = configDao.getAllConfigs()
                    val deduplicatedForSnapshots = getDeduplicatedConfigs(updatedConfigs)

                    for (config in agencyConfigs) {
                        if (isStopped) break
                        val stopException = result.stopErrors[config.stopId]
                        if (stopException != null) {
                            val error = TransitError.fromException(stopException)
                            val current = configDao.getConfig(config.widgetId) ?: continue
                            if (current.lastFetchedAt > config.lastFetchedAt) continue
                            configDao.updateFreshness(config.widgetId, current.lastFetchedAt, error.label)
                        } else {
                            configDao.updateFreshness(config.widgetId, fetchedAt, null)
                        }
                        settle(config.widgetId)

                        if (deduplicatedForSnapshots.any { it.widgetId == config.widgetId }) {
                            try {
                                val latestConfig = configDao.getConfig(config.widgetId)
                                if (latestConfig != null) {
                                    val deps = departureDao.getDeparturesForStop(latestConfig.stopId)
                                    val isGlobalActive = goModeManager.isGoModeActive
                                    val isTarget = isGlobalActive && latestConfig.widgetId == activeGoModeWidgetId
                                    val snapshot = buildSnapshot(
                                        config = latestConfig,
                                        departures = deps,
                                        goModeActive = isTarget,
                                        goModeExpiresAt = goModeManager.goModeExpiresAt,
                                        goModeTarget = isTarget
                                    )
                                    pusher.pushSnapshot(snapshot, isFetchResult = true)
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                    val error = TransitError.fromException(e)
                    val updatedConfigs = configDao.getAllConfigs()
                    val deduplicatedForSnapshots = getDeduplicatedConfigs(updatedConfigs)

                    for (config in agencyConfigs) {
                        if (isStopped) break
                        val current = configDao.getConfig(config.widgetId) ?: continue
                        if (current.lastFetchedAt > config.lastFetchedAt) continue
                        configDao.updateFreshness(config.widgetId, current.lastFetchedAt, error.label)
                        settle(config.widgetId)

                        if (deduplicatedForSnapshots.any { it.widgetId == config.widgetId }) {
                            try {
                                val latestConfig = configDao.getConfig(config.widgetId)
                                if (latestConfig != null) {
                                    val deps = departureDao.getDeparturesForStop(latestConfig.stopId)
                                    val isGlobalActive = goModeManager.isGoModeActive
                                    val isTarget = isGlobalActive && latestConfig.widgetId == activeGoModeWidgetId
                                    val snapshot = buildSnapshot(
                                        config = latestConfig,
                                        departures = deps,
                                        goModeActive = isTarget,
                                        goModeExpiresAt = goModeManager.goModeExpiresAt,
                                        goModeTarget = isTarget
                                    )
                                    pusher.pushSnapshot(snapshot, isFetchResult = true)
                                }
                            } catch (e2: Exception) {
                                e2.printStackTrace()
                            }
                        }
                    }
                } finally {
                    // Covers widgets skipped above, so none is left animating.
                    agencyConfigs.forEach { settle(it.widgetId) }
                }
            }
        } finally {
            animating.toList().forEach { settle(it) }
        }

        try {
            val allStopIds = configDao.getAllConfigs().map { it.stopId }.distinct()
            pusher.pushStopIndex(allStopIds)
        } catch (e: Exception) {
            e.printStackTrace()
        }


        // Keep the process alive until every widget has settled.
        settling.awaitAll()

        if (isGoModeOnly && goModeManager.isGoModeActive) {
            GoModeNotificationService.update(context)
            WorkManager.getInstance(context).enqueueUniqueWork(
                TransitWidget.GO_MODE_FETCH_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<FetchWorker>()
                    .setInputData(workDataOf(KEY_GO_MODE_ONLY to true))
                    .setInitialDelay(GoModeManager.GO_MODE_INTERVAL_MS, TimeUnit.MILLISECONDS)
                    .build()
            )
        } else if (!isGoModeOnly && !goModeManager.isGoModeActive && goModeManager.goModeExpiresAt > 0L) {
            goModeManager.goModeExpiresAt = 0L
        }

        return Result.success()
    }
}
