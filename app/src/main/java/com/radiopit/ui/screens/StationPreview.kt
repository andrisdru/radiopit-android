package com.radiopit.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.radiopit.ui.viewmodel.RadioViewModel
import com.radiopit.usb.UsbAudioSink
import com.radiopit.usb.UsbDirectController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class PreviewStatus { Idle, Loading, Playing }

/**
 * The ▶ on a search result: hear a station before adding it. The web app has the same feature
 * (`startPreview` in web/public/app.js) and the rules are deliberately the same.
 *
 * It owns a second, bare ExoPlayer instead of going through [RadioViewModel.playStation]: that
 * would replace the current station, fill the notification and start now-playing polling for a
 * station that is not in the library. The real player is only paused, never stopped or replaced,
 * and a preview makes no metadata requests, so it adds nothing to the listening figures.
 *
 * One preview at a time. It ends when the row is picked, the tab changes, the stream fails or
 * ends, something else takes audio focus, or the screen goes away.
 */
class StationPreview(
    private val context: Context,
    private val viewModel: RadioViewModel,
    private val scope: CoroutineScope
) {
    /** Id of the station being previewed, or null. Read from composables, so it is snapshot state. */
    var activeId: String? by mutableStateOf(null)
        private set
    private var status by mutableStateOf(PreviewStatus.Idle)

    private var player: ExoPlayer? = null
    private var job: Job? = null
    private var timeoutJob: Job? = null

    // The DAC vanishing (cable pulled) must end a preview too, not let it carry on out of the speaker.
    private val lostJob: Job = scope.launch {
        UsbDirectController.deviceLost.collect { if (activeId != null) stop() }
    }

    fun statusOf(id: String): PreviewStatus = if (id == activeId) status else PreviewStatus.Idle

    /** Second tap on the same row stops; a tap on another row replaces the preview. */
    fun toggle(id: String, url: String) {
        if (activeId == id) {
            stop()
            return
        }
        stop()
        activeId = id
        status = PreviewStatus.Loading
        viewModel.pauseForPreview()
        // Whether a DAC can take over is only known now, not when the player was first built.
        player?.setHandleAudioBecomingNoisy(!UsbDirectController.canTakeOver)
        // Dead streams are the main reason to preview at all, so say so rather than spin. The
        // clock starts here, not after play(): resolving a dead .pls can itself take a while.
        timeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (status == PreviewStatus.Loading) fail()
        }
        job = scope.launch {
            try {
                val item = viewModel.previewMediaItem(url)
                val p = ensurePlayer()
                p.setMediaItem(item)
                p.prepare()
                p.play()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail()
            }
        }
    }

    fun stop() {
        // Clear the id first: the player's own callbacks for this stop() check it and stand down.
        activeId = null
        status = PreviewStatus.Idle
        job?.cancel()
        job = null
        timeoutJob?.cancel()
        timeoutJob = null
        player?.run {
            stop()
            clearMediaItems()
        }
    }

    fun release() {
        lostJob.cancel()
        stop()
        player?.release()
        player = null
    }

    private fun fail() {
        stop()
        Toast.makeText(context, "Can't play this station", Toast.LENGTH_SHORT).show()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        // Same data source as RadioPlayerService, so a stream that plays there plays here:
        // many radio servers bounce http<->https and ExoPlayer refuses that by default.
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(
                mapOf(
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36",
                    "Icy-MetaData" to "1"
                )
            )
        // With "USB direct output" on, our driver has taken the DAC away from Android, so a bare
        // player would play into an output nobody can hear. The same sink as the real player sends
        // the preview to the DAC as well; it takes the DAC over from the paused station and the
        // station takes it back when it resumes.
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = UsbAudioSink(
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            )
        }
        return ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            // Claiming the DAC reads as "becoming noisy"; the preview would take that as a reason to give up.
            .setHandleAudioBecomingNoisy(!UsbDirectController.canTakeOver)
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (activeId == null) return
                        when (state) {
                            Player.STATE_READY -> {
                                status = PreviewStatus.Playing
                            }
                            // A live stream has no end: ENDED means the connection closed.
                            Player.STATE_ENDED -> stop()
                        }
                    }

                    // Audio focus lost to a call or another app, or headphones unplugged: the
                    // button must not keep claiming the preview is playing. If it never got as
                    // far as playing (focus refused during a call, say), tell the user why the
                    // spinner went away instead of just dropping it.
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (playWhenReady || activeId == null) return
                        if (status == PreviewStatus.Loading) fail() else stop()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (activeId != null) fail()
                    }
                })
                player = p
            }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000L
    }
}
