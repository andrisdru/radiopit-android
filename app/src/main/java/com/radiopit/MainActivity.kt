package com.radiopit

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.rememberNavController
import com.google.android.gms.cast.framework.CastContext
import com.radiopit.ui.navigation.NavGraph
import com.radiopit.ui.theme.RadioAppTheme
import com.radiopit.ui.viewmodel.RadioViewModel

class MainActivity : AppCompatActivity() {

    private var pendingShareToken by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingShareToken = extractShareToken(intent)
        // NEARBY_WIFI_DEVICES is required on Android 13+ for Cast mDNS discovery
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
                != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES),
                0
            )
        }
        try {
            CastContext.getSharedInstance(this, ContextCompat.getMainExecutor(this))
        } catch (_: Exception) {
            // Cast not available (e.g. no Google Play Services)
        }
        setContent {
            RadioAppTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    val viewModel: RadioViewModel = viewModel()
                    LaunchedEffect(pendingShareToken) {
                        pendingShareToken?.let { token ->
                            viewModel.setPendingImportToken(token)
                            pendingShareToken = null
                        }
                    }
                    NavGraph(navController = navController, viewModel = viewModel)
                }
            }
        }
        keepComposeInsetsInSync()
    }

    /**
     * After the visualizer hid and re-showed the system bars, Compose could be left with zero insets
     * for good: every screen then drew its top bar under the status bar and its player bar under the
     * navigation bar, although the window itself reported both bars as visible. Observed on a Galaxy
     * running Android 16 (visualizer open, wait for the bars to auto-hide, press back).
     *
     * Compose follows system-bar animations through a callback of its own. With no ancestor view
     * registering one too, an animation's end could go missing and Compose then ignores every later
     * inset update. A pass-through callback on the root view that dispatches to its subtree fixed it
     * every time, and the same round trip without it breaks every time.
     */
    private fun keepComposeInsetsInSync() {
        ViewCompat.setWindowInsetsAnimationCallback(
            window.decorView,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: List<WindowInsetsAnimationCompat>
                ) = insets
            }
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingShareToken = extractShareToken(intent)
    }

    private fun extractShareToken(intent: Intent): String? {
        val path = intent.data?.path ?: return null
        return Regex(
            "/share/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})",
            RegexOption.IGNORE_CASE
        ).find(path)?.groupValues?.get(1)
    }
}
