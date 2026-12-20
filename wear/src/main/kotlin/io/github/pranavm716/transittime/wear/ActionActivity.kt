package io.github.pranavm716.transittime.wear

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import androidx.wear.tiles.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ActionActivity : Activity() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    companion object {
        const val EXTRA_ACTION = "action"
        const val EXTRA_STOP_ID = "stopId"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.getStringExtra(EXTRA_ACTION) ?: run { finish(); return }

        if (action == "open_app") {
            val tv = TextView(this).apply {
                text = "Go Mode Active\nSwipe to dismiss"
                gravity = Gravity.CENTER
                textSize = 18f
            }
            setContentView(tv)
            return
        }

        if (action == "open_stop") {
            val stopId = intent.getStringExtra("stopId")
            if (stopId != null) {
                val cache = WearLocalCache(this)
                cache.saveCurrentStopId(stopId)
                val stopIds = cache.getStopIds()
                val index = stopIds.indexOf(stopId)
                if (index != -1) {
                    cache.saveCurrentIndex(index)
                }
                TileService.getUpdater(this).requestUpdate(TransitTileService::class.java)
            }
            finish()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                return
            }
        }

        startAction()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startAction()
        } else {
            finish()
        }
    }

    private fun startAction() {
        val action = intent.getStringExtra(EXTRA_ACTION) ?: run { finish(); return }

        GoModeNotificationService.update(this@ActionActivity)

        scope.launch {
            try {
                val cache = WearLocalCache(this@ActionActivity)
                // Prefer an explicitly-passed stopId (e.g. from the notification pill) over the
                // cached current tile, so we always act on the correct go mode target.
                val currentStopId = intent.getStringExtra(EXTRA_STOP_ID) ?: cache.getCurrentStopId()
                if (currentStopId != null) {
                    TileActions.apply(action, currentStopId, cache)
                    // Show the response before contacting the phone, which can be slow.
                    TileService.getUpdater(this@ActionActivity)
                        .requestUpdate(TransitTileService::class.java)
                }
                if (action == TileActions.TOGGLE_GO_MODE) {
                    GoModeNotificationService.update(this@ActionActivity)
                }
                TileActions.sendToPhone(this@ActionActivity, action, currentStopId)
            } catch (e: Exception) {
                Log.e("ActionActivity", "error sending message", e)
            } finally {
                withContext(Dispatchers.Main) { finish() }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
