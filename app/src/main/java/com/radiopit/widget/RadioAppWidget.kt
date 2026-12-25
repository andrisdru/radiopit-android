package com.radiopit.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.imageLoader
import coil.request.ImageRequest
import com.radiopit.MainActivity
import com.radiopit.R
import com.radiopit.service.RadioPlayerService

/**
 * Home-screen widget showing the current station with play/pause + stop controls.
 * Controls route through a short-lived [MediaController] bound to the player's session.
 */
class RadioAppWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_TOGGLE -> controllerAction(context) { c ->
                if (c.isPlaying) c.pause() else c.play()
            }
            ACTION_STOP -> controllerAction(context) { c -> c.stop() }
        }
    }

    /**
     * Build a controller, run [block], then release.
     *
     * Binds with the *application* context, not the receiver's [Context]: a BroadcastReceiver's
     * Context is a ReceiverRestrictedContext that forbids bindService(), and MediaController.Builder
     * binds to the MediaSessionService under the hood — using the receiver context throws
     * ReceiverCallNotAllowedException and crashes the app. goAsync keeps the process alive for the
     * async connect; the whole thing is guarded so a binding failure can never crash the receiver.
     */
    private fun controllerAction(context: Context, block: (MediaController) -> Unit) {
        val app = context.applicationContext
        val pending = goAsync()
        runCatching {
            val token = SessionToken(app, ComponentName(app, RadioPlayerService::class.java))
            val future = MediaController.Builder(app, token).buildAsync()
            future.addListener({
                runCatching { future.get().let(block) }
                // Release only after the command has settled, so it isn't dropped before delivery;
                // then refresh the widget as a backstop to the service's own state callbacks.
                Handler(Looper.getMainLooper()).postDelayed({
                    runCatching { MediaController.releaseFuture(future) }
                    updateAll(app)
                    pending.finish()
                }, 400)
            }, ContextCompat.getMainExecutor(app))
        }.onFailure { pending.finish() }
    }

    companion object {
        private const val ACTION_TOGGLE = "com.radiopit.widget.TOGGLE"
        private const val ACTION_STOP = "com.radiopit.widget.STOP"

        fun updateAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, RadioAppWidget::class.java))
            if (ids.isEmpty()) return
            // Base update with the placeholder icon...
            val views = buildViews(context, null)
            ids.forEach { mgr.updateAppWidget(it, views) }
            // ...then swap in the station/track artwork once it loads.
            loadArtwork(context, ids)
        }

        private fun loadArtwork(context: Context, ids: IntArray) {
            val url = RadioPlayerService.widgetArtworkUrl.value?.takeIf { it.isNotBlank() } ?: return
            val request = ImageRequest.Builder(context)
                .data(url)
                .allowHardware(false) // RemoteViews can't use hardware bitmaps
                .size(144)
                .target(onSuccess = { drawable ->
                    val mgr = AppWidgetManager.getInstance(context) ?: return@target
                    val withArt = buildViews(context, drawable.toBitmap())
                    ids.forEach { mgr.updateAppWidget(it, withArt) }
                })
                .build()
            context.imageLoader.enqueue(request)
        }

        private fun buildViews(context: Context, artwork: Bitmap?): RemoteViews {
            val playing = RadioPlayerService.isPlaying.value
            val title = RadioPlayerService.stationName.value?.takeIf { it.isNotBlank() } ?: "RadioPit"
            val nowPlaying = RadioPlayerService.streamTitle.value

            return RemoteViews(context.packageName, R.layout.widget_radio).apply {
                if (artwork != null) setImageViewBitmap(R.id.widget_icon, artwork)
                else setImageViewResource(R.id.widget_icon, R.drawable.ic_radiopit_logo)
                setTextViewText(R.id.widget_station, title)
                setTextViewText(R.id.widget_track, nowPlaying ?: if (playing) "Playing" else "Tap to play")
                setImageViewResource(
                    R.id.widget_toggle,
                    if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
                )
                setOnClickPendingIntent(R.id.widget_toggle, broadcast(context, ACTION_TOGGLE, 1))
                setOnClickPendingIntent(R.id.widget_stop, broadcast(context, ACTION_STOP, 2))
                setOnClickPendingIntent(R.id.widget_root, openApp(context))
            }
        }

        private fun broadcast(context: Context, action: String, req: Int): PendingIntent {
            val intent = Intent(context, RadioAppWidget::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context, req, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun openApp(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
