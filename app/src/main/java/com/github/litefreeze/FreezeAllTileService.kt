package com.github.litefreeze

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean

class FreezeAllTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isWorking = AtomicBoolean(false)

    override fun onStartListening() {
        super.onStartListening()
        // 零包扫描：仅读本地缓存刷新磁贴，杜绝每次下拉通知栏触发 IPC 耗电
        updateTileFromCache()
    }

    override fun onClick() {
        super.onClick()
        if (!isWorking.compareAndSet(false, true)) return

        FreezeManager.ioExecutor.execute {
            try {
                if (!FreezeManager.isDeviceOwner(this)) {
                    mainHandler.post {
                        Toast.makeText(this, "尚未激活设备所有者", Toast.LENGTH_SHORT).show()
                        updateTileFromCache()
                    }
                    return@execute
                }
                val count = FreezeManager.freezeAllManaged(this)
                mainHandler.post {
                    val msg = if (count > 0) "已冻结 $count 个应用" else "已全部冻结"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    updateTileFromCache()
                }
            } finally {
                isWorking.set(false)
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun updateTileFromCache() {
        val tile = qsTile ?: return
        if (!FreezeManager.getCachedIsDeviceOwner(this)) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.subtitle = "未激活 DO"
            tile.updateTile()
            return
        }
        val unfrozen = FreezeManager.getCachedUnfrozenCount(this)
        when {
            unfrozen > 0 -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "待冻 $unfrozen 个"
            }
            unfrozen == 0 -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "已全部冻结"
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "点此冻结"
            }
        }
        tile.updateTile()
    }
}
