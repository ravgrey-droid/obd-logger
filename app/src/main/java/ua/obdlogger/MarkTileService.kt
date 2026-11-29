package ua.obdlogger

import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/** Плитка у шторці: позначити проблему одним дотиком. */
class MarkTileService : TileService() {

    override fun onStartListening() {
        qsTile?.apply {
            state = if (LoggerState.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "OBD: Проблема"
            updateTile()
        }
    }

    override fun onClick() {
        if (!LoggerState.running) {
            Toast.makeText(this, "OBD-логер не запущено", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startService(Intent(this, LoggerService::class.java).setAction(LoggerService.ACTION_MARK))
            Toast.makeText(this, "⚠ Позначено", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }
}
