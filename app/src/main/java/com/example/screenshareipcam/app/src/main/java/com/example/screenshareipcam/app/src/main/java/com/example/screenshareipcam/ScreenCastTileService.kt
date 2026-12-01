package com.example.screenshareipcam

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.net.Inet4Address
import java.net.NetworkInterface

class ScreenCastTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState(ScreenRtspService.isRunning)
    }

    override fun onClick() {
        super.onClick()
        if (ScreenRtspService.isRunning) {
            val stopIntent = Intent(this, ScreenRtspService::class.java).apply {
                action = ScreenRtspService.ACTION_STOP
            }
            startService(stopIntent)
            syncTileState(isStreaming = false)
        } else {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_AUTO_START, true)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    201,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(launchIntent)
            }
        }
    }

    private fun syncTileState(isStreaming: Boolean) {
        val tile = qsTile ?: return
        tile.label = "Screen IP Cam"

        if (isStreaming) {
            tile.state = Tile.STATE_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val ip = getLocalIpAddress() ?: "Active"
                tile.subtitle = "$ip:${ScreenRtspService.RTSP_PORT}"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Off"
            }
        }
        tile.updateTile()
    }

    private fun getLocalIpAddress(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (intf in interfaces) {
            if (!intf.isUp || intf.isLoopback) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }
}
