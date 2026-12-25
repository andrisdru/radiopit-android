package com.radiopit.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.compose.AsyncImage
import com.radiopit.audiofx.VisualizerController
import com.radiopit.usb.UsbDirectController
import com.radiopit.ui.viewmodel.RadioViewModel
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private val VIZ_MODES = listOf("bars", "mirror", "circle")

@Composable
fun VisualizerScreen(viewModel: RadioViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val sessionId by viewModel.audioSessionId.collectAsState()
    val vizMode by viewModel.vizMode.collectAsState()
    val station by viewModel.currentStation.collectAsState()
    val streamTitle by viewModel.streamTitle.collectAsState()
    val artworkUrl by viewModel.streamArtworkUrl.collectAsState()

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasPermission) permLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    // Bind/unbind the visualizer to the live audio session. Playing straight to a USB DAC needs no
    // recording permission: the samples come from our own USB driver, not from capturing the output.
    val usbState by UsbDirectController.state.collectAsState()
    val usbActive = usbState.activeInfo != null
    DisposableEffect(sessionId, hasPermission, usbActive) {
        if ((hasPermission || usbActive) && sessionId != 0) VisualizerController.start(sessionId)
        onDispose { VisualizerController.stop() }
    }

    // The source delivers a new spectrum only every 33-50 ms, so drawing on arrival would cap the
    // animation at 20-30 fps and make every bar jump. Instead one loop runs per display frame:
    // it eases the bars toward the latest snapshot and bumps `frameTick`, which the Canvas reads
    // so that it redraws every frame. The data is read with .value, not collectAsState(), so a new
    // snapshot does not recompose the screen.
    val smoother = remember { SpectrumSmoother() }
    var frameTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(hasPermission) {
        if (!hasPermission) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 0f else (now - last) / 1_000_000_000f
                last = now
                smoother.step(VisualizerController.magnitudes.value, dt)
                frameTick = now
            }
        }
    }

    // Controls the device's status + navigation bars so the visualization can go fully immersive.
    val view = LocalView.current
    val insetsController = remember(view) {
        view.context.findActivity()?.window?.let { WindowCompat.getInsetsController(it, view) }
    }
    // Restore the system bars when leaving the screen. The behavior must be reset to default too:
    // leaving it on transient-swipe makes the restored bars float over content (no layout inset),
    // which pushes the rest of the app's UI under the system navigation bar.
    DisposableEffect(insetsController, view) {
        insetsController?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            insetsController?.apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                show(WindowInsetsCompat.Type.systemBars())
            }
            // show() is animated, and while the bars were hidden the window reported a zero bottom
            // inset. If no fresh dispatch lands once they are back, that zero stays the last value
            // Compose ever saw and the next screen's navigationBarsPadding() collapses to nothing —
            // which is how the mini player ends up sitting underneath the navigation bar. Ask for
            // insets again now, and once more after the show animation has had a frame to settle.
            ViewCompat.requestApplyInsets(view)
            view.post { ViewCompat.requestApplyInsets(view) }
        }
    }

    // Auto-hiding chrome: the app overlay AND the system bars (status + bottom home/back) show
    // briefly on entry and after each tap, then everything fades/slides away so the visualization
    // fills the screen. Each tap bumps `interactionTick` to restart the timer.
    var controlsVisible by remember { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    LaunchedEffect(interactionTick) {
        controlsVisible = true
        insetsController?.show(WindowInsetsCompat.Type.systemBars())
        delay(3000)
        controlsVisible = false
        // The nav exit animation keeps this screen alive for a moment after leave(); don't let a
        // timer that was already running hide the bars again underneath the screen we're going to.
        if (!leaving) insetsController?.hide(WindowInsetsCompat.Type.systemBars())
    }

    // Bring the bars back BEFORE navigating, not only in onDispose above. Navigation keeps this
    // screen composed through the exit animation, so the destination is first laid out while the
    // bars are still hidden and sees a zero bottom inset — its player bar then ends up behind the
    // navigation bar. Back gesture/button while the bars are hidden is the common trigger.
    // Guarded: the screen stays composed through the exit animation, and a second back/close in
    // that window would pop the destination underneath as well.
    val leave: () -> Unit = leave@{
        if (leaving) return@leave
        leaving = true
        insetsController?.show(WindowInsetsCompat.Type.systemBars())
        onBack()
    }
    BackHandler(enabled = !leaving, onBack = leave)

    // When the now-playing track changes, surface just the station/track info for a longer beat so
    // you can read what's playing — without flashing the system bars or the "tap to change" hint.
    var songInfoVisible by remember { mutableStateOf(false) }
    LaunchedEffect(streamTitle) {
        if (streamTitle != null) {
            songInfoVisible = true
            delay(10_000)
            songInfoVisible = false
        } else {
            songInfoVisible = false
        }
    }
    val stationInfoVisible = controlsVisible || songInfoVisible

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(vizMode) {
                detectTapGestures(onTap = {
                    // First tap just reveals the chrome; a tap while it's visible cycles the mode.
                    if (controlsVisible) {
                        val next = VIZ_MODES[(VIZ_MODES.indexOf(vizMode).coerceAtLeast(0) + 1) % VIZ_MODES.size]
                        viewModel.setVizMode(next)
                    }
                    interactionTick++
                })
            }
    ) {
        if (!hasPermission) {
            Text(
                "Microphone permission is required to visualize audio output.",
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp)
            )
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                frameTick // read so this block is redrawn on every animation frame
                val levels = smoother.levels
                if (levels.isEmpty()) return@Canvas
                when (vizMode) {
                    "mirror" -> drawMirror(levels, smoother.peaks)
                    "circle" -> drawCircle(levels)
                    else -> drawBars(levels, smoother.peaks)
                }
            }
        }

        // Station + now-playing track info
        AnimatedVisibility(
            visible = stationInfoVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart)
        ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                // Use safeDrawing (not statusBars) so the info clears the camera cutout even while
                // the status bar is hidden — otherwise it sits right behind the punch-hole.
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .padding(start = 16.dp, top = 12.dp, end = 64.dp)
        ) {
            if (artworkUrl != null) {
                AsyncImage(
                    model = artworkUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(MaterialTheme.shapes.small)
                )
                Spacer(Modifier.width(12.dp))
            }
            Column {
                Text(
                    text = station?.name ?: "RadioPit",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (streamTitle != null) {
                    Text(
                        text = streamTitle!!,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.75f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        }

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Text(
                text = vizMode.replaceFirstChar { it.uppercase() } + "  ·  tap to change",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.6f),
                modifier = Modifier.padding(bottom = 32.dp)
            )
        }

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopEnd)
        ) {
            IconButton(
                onClick = leave,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(8.dp)
            ) {
                Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
            }
        }
    }
}

private fun Context.findActivity(): Activity? {
    var ctx: Context = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

private fun barColor(v: Float): Color {
    // green -> yellow -> red as magnitude rises
    val hue = (120f * (1f - v)).coerceIn(0f, 120f)
    return Color.hsv(hue, 0.9f, 1f)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBars(mags: FloatArray, peaks: FloatArray) {
    val n = mags.size
    val barW = size.width / n
    val capH = 3.dp.toPx()
    for (i in 0 until n) {
        val h = mags[i] * size.height
        drawRect(
            color = barColor(mags[i]),
            topLeft = androidx.compose.ui.geometry.Offset(i * barW, size.height - h),
            size = androidx.compose.ui.geometry.Size(barW * 0.8f, h)
        )
        // The falling peak marker, sitting just above the bar like the web player's.
        val ph = peaks[i] * size.height
        drawRect(
            color = barColor(peaks[i]),
            topLeft = androidx.compose.ui.geometry.Offset(i * barW, size.height - ph - capH),
            size = androidx.compose.ui.geometry.Size(barW * 0.8f, capH)
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMirror(mags: FloatArray, peaks: FloatArray) {
    val n = mags.size
    val barW = size.width / n
    val mid = size.height / 2f
    val capH = 3.dp.toPx()
    for (i in 0 until n) {
        val h = mags[i] * mid
        drawRect(
            color = barColor(mags[i]),
            topLeft = androidx.compose.ui.geometry.Offset(i * barW, mid - h),
            size = androidx.compose.ui.geometry.Size(barW * 0.8f, h * 2f)
        )
        // Peak markers above and below the mirrored bar.
        val ph = peaks[i] * mid
        val capSize = androidx.compose.ui.geometry.Size(barW * 0.8f, capH)
        drawRect(barColor(peaks[i]), androidx.compose.ui.geometry.Offset(i * barW, mid - ph - capH), capSize)
        drawRect(barColor(peaks[i]), androidx.compose.ui.geometry.Offset(i * barW, mid + ph), capSize)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCircle(mags: FloatArray) {
    val n = mags.size
    val cx = size.width / 2f
    val cy = size.height / 2f
    val radius = min(size.width, size.height) / 4f
    for (i in 0 until n) {
        val angle = (i.toFloat() / n) * 2f * Math.PI.toFloat()
        val len = mags[i] * radius
        val sx = cx + cos(angle) * radius
        val sy = cy + sin(angle) * radius
        val ex = cx + cos(angle) * (radius + len)
        val ey = cy + sin(angle) * (radius + len)
        drawLine(
            color = barColor(mags[i]),
            start = androidx.compose.ui.geometry.Offset(sx, sy),
            end = androidx.compose.ui.geometry.Offset(ex, ey),
            strokeWidth = 6f
        )
    }
}
