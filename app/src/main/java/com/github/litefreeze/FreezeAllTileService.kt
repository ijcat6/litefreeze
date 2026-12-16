package com.github.litefreeze

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import java.util.concurrent.Executors

class FreezeAllTileService : TileService() {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        if (!FreezeManager.isDeviceOwner(this)) {
            Toast.makeText(this, "尚未激活设备所有者", Toast.LENGTH_SHORT).show()
            refreshTileState()
            return
        }

        executor.execute {
            val count = FreezeManager.freezeAllManaged(this)
            mainHandler.post {
                val msg = if (count > 0) "已冻结 $count 个应用" else "冷冻室应用已全部冻结"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                refreshTileState()
            }
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        if (!FreezeManager.isDeviceOwner(this)) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.subtitle = "未激活 DO"
            tile.updateTile()
            return
        }
        val unfrozen = FreezeManager.countUnfrozenManaged(this)
        tile.state = if (unfrozen > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (unfrozen > 0) "待冻结 $unfrozen 个" else "已全部冻结"
        tile.updateTile()
    }
}
