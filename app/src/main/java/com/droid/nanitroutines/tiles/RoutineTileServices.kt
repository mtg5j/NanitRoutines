package com.droid.nanitroutines.tiles

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.droid.nanitroutines.AppContainer
import com.droid.nanitroutines.domain.model.RoutineType
import com.droid.nanitroutines.widget.RoutineWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

abstract class BaseRoutineTileService(
    private val routineType: RoutineType
) : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = routineType.displayName
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                subtitle = "Running..."
            }
            updateTile()
        }

        val container = AppContainer.getInstance(applicationContext)
        val config = container.tokenStore.loadRoutineConfig(routineType)

        scope.launch {
            val report = withTimeoutOrNull(12_000L) {
                val validToken = container.authApi.ensureValidAccessToken(container.tokenStore)
                    .getOrDefault(container.tokenStore.accessToken)
                var device = container.tokenStore.getSelectedDevice()
                if ((device == null || device.cameraUid.isBlank()) && validToken.isNotBlank()) {
                    val discovered = container.authApi.fetchBabiesAndDevices(validToken)
                        .getOrNull()?.firstOrNull()
                    if (discovered != null) {
                        container.tokenStore.saveSelectedDevice(discovered)
                        device = discovered
                    }
                }

                container.executeRoutineUseCase.execute(
                    config = config,
                    accessToken = validToken,
                    device = device
                )
            }
            val success = report?.overallSuccess == true
            container.tokenStore.lastRoutineSummary = if (success) {
                "${routineType.displayName} triggered via Quick Tile"
            } else {
                "⚠️ ${routineType.displayName} failed via Quick Tile"
            }
            RoutineWidgetProvider.refreshAllWidgets(applicationContext)

            qsTile?.apply {
                state = if (success) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    subtitle = if (success) "Done" else "Failed"
                }
                updateTile()
            }
        }
    }
}

class NaptimeTileService : BaseRoutineTileService(RoutineType.NAPTIME)

class WakeupTileService : BaseRoutineTileService(RoutineType.WAKEUP)
