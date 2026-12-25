package com.radiopit.service

import android.content.ComponentName
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.media3.common.Player
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.radiopit.R

/**
 * Quick Settings tile that toggles play/pause of the current/last station through the same
 * MediaSession the app and notification use.
 */
class PlaybackTileService : TileService() {

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = refreshTile()
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) = refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        connect()
    }

    override fun onStopListening() {
        super.onStopListening()
        release()
    }

    override fun onClick() {
        super.onClick()
        val c = controller
        if (c == null) {
            connect()
            return
        }
        if (c.isPlaying) c.pause()
        else if (c.currentMediaItem != null) c.play()
        else c.play() // resumption path handles an empty queue
        refreshTile()
    }

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, RadioPlayerService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            controller = runCatching { future.get() }.getOrNull()
            controller?.addListener(playerListener)
            refreshTile()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun release() {
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val playing = controller?.isPlaying == true
        tile.state = if (playing) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "RadioPit"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_radiopit_logo)
        tile.updateTile()
    }
}
