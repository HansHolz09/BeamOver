package dev.hansholz.beamover.tile

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import dev.hansholz.beamover.MainActivity
import dev.hansholz.beamover.R

/** Never touches the engine: binding the tile must stay instant. */
class ReceiveTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        render()
    }

    override fun onStartListening() {
        super.onStartListening()
        render()
    }

    override fun onClick() {
        super.onClick()
        // On the lock screen, unlock first: BeamOver's content is not meant for strangers.
        if (isLocked) unlockAndRun(::openApp) else openApp()
    }

    private fun render() {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        // Without a subtitle the system repeats the label.
        tile.subtitle = getString(R.string.tile_subtitle)
        tile.updateTile()
    }

    private fun openApp() {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") // the only variant before Android 14
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        @RequiresApi(33)
        fun requestAdd(context: Context, onResult: (String?) -> Unit) {
            val statusBar = context.getSystemService(StatusBarManager::class.java) ?: return onResult(context.getString(R.string.tile_failed))
            runCatching {
                statusBar.requestAddTileService(
                    ComponentName(context, ReceiveTileService::class.java),
                    context.getString(R.string.tile_label),
                    Icon.createWithResource(context, R.drawable.ic_tile),
                    context.mainExecutor,
                ) { result ->
                    onResult(
                        when (result) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> context.getString(R.string.tile_added)
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> context.getString(R.string.tile_already_added)
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                            else -> context.getString(R.string.tile_failed)
                        },
                    )
                }
            }.onFailure { onResult(context.getString(R.string.tile_failed)) }
        }
    }
}
