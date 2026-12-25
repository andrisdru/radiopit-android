package com.radiopit.ui.navigation

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.radiopit.data.remote.RemoteController
import com.radiopit.ui.screens.AboutScreen
import com.radiopit.ui.screens.AddEditPlaylistScreen
import com.radiopit.ui.screens.AddEditStationScreen
import com.radiopit.ui.screens.AuthScreen
import com.radiopit.ui.screens.EqualizerScreen
import com.radiopit.ui.screens.HomeScreen
import com.radiopit.ui.screens.NowPlayingScreen
import com.radiopit.ui.screens.SettingsScreen
import com.radiopit.ui.screens.SongHistoryScreen
import com.radiopit.ui.screens.TasteScreen
import com.radiopit.ui.screens.VisualizerScreen
import com.radiopit.ui.viewmodel.RadioViewModel
import kotlinx.coroutines.Dispatchers

object Routes {
    const val AUTH = "auth"
    const val HOME = "home"
    const val ADD_STATION = "add_station?playlistId={playlistId}&tag={tag}"
    const val EDIT_STATION = "edit_station/{stationId}"
    const val ADD_PLAYLIST = "add_playlist"
    const val EDIT_PLAYLIST = "edit_playlist/{playlistId}"
    const val ABOUT = "about"
    const val HISTORY = "history"
    const val EQUALIZER = "equalizer"
    const val VISUALIZER = "visualizer"
    const val NOW_PLAYING = "now_playing"
    const val SETTINGS = "settings"

    fun addStation(playlistId: String? = null) =
        if (playlistId != null) "add_station?playlistId=$playlistId" else "add_station"
    /** The Add Station search, opened with [tag] searched (a tag tapped in "Station info"). */
    fun searchTag(tag: String, playlistId: String? = null) =
        "add_station?tag=${Uri.encode(tag)}" + (playlistId?.let { "&playlistId=$it" } ?: "")
    fun editStation(stationId: String) = "edit_station/$stationId"
    fun editPlaylist(playlistId: String) = "edit_playlist/$playlistId"
}

@Composable
fun NavGraph(navController: NavHostController, viewModel: RadioViewModel) {
    val isAuthenticated by viewModel.isAuthenticated.collectAsState()

    NavHost(
        navController = navController,
        startDestination = if (isAuthenticated) Routes.HOME else Routes.AUTH
    ) {
        composable(Routes.AUTH) {
            AuthScreen(
                viewModel = viewModel,
                onAuthenticated = {
                    viewModel.finalizeAuthentication()
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.AUTH) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.HOME) {
            // The first-run genre picker stands in for Home rather than lying over it, so nothing
            // underneath can be tapped, focused or opened while it is up.
            val taste by viewModel.taste.state.collectAsState(Dispatchers.Main.immediate)
            if (taste.open) {
                TasteScreen(viewModel = viewModel, state = taste)
            } else HomeScreen(
                viewModel = viewModel,
                onAddStation = { playlistId -> navController.navigate(Routes.addStation(playlistId)) },
                onSearchTag = { tag, playlistId -> navController.navigate(Routes.searchTag(tag, playlistId)) },
                onEditStation = { id -> navController.navigate(Routes.editStation(id)) },
                onAddPlaylist = { navController.navigate(Routes.ADD_PLAYLIST) },
                onEditPlaylist = { id -> navController.navigate(Routes.editPlaylist(id)) },
                onAbout = { navController.navigate(Routes.ABOUT) },
                onHistory = { navController.navigate(Routes.HISTORY) },
                onEqualizer = { navController.navigate(Routes.EQUALIZER) },
                onVisualizer = { navController.navigate(Routes.VISUALIZER) },
                onNowPlaying = { navController.navigate(Routes.NOW_PLAYING) },
                onSettings = { navController.navigate(Routes.SETTINGS) },
                onLogout = {
                    navController.navigate(Routes.AUTH) {
                        popUpTo(Routes.HOME) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.ABOUT) {
            AboutScreen(viewModel = viewModel, onBack = { navController.popBackStack() })
        }

        composable(Routes.HISTORY) {
            SongHistoryScreen(viewModel = viewModel, onBack = { navController.popBackStack() })
        }

        composable(Routes.EQUALIZER) {
            // With a remote player selected this screen edits that player's EQ, not this phone's.
            val remoteDevice by viewModel.remote.activeDevice.collectAsState()
            EqualizerScreen(
                onBack = { navController.popBackStack() },
                remoteDevice = remoteDevice?.name,
                remoteBitPerfect = remoteDevice?.state?.mode == RemoteController.MODE_BITPERFECT
            )
        }

        composable(Routes.NOW_PLAYING) {
            NowPlayingScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onHistory = { navController.navigate(Routes.HISTORY) }
            )
        }

        composable(Routes.VISUALIZER) {
            VisualizerScreen(viewModel = viewModel, onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(viewModel = viewModel, onBack = { navController.popBackStack() })
        }

        composable(Routes.ADD_STATION) { backStackEntry ->
            val preselectedPlaylistId = backStackEntry.arguments?.getString("playlistId")
            AddEditStationScreen(
                viewModel = viewModel,
                stationId = null,
                preselectedPlaylistId = preselectedPlaylistId,
                initialTag = backStackEntry.arguments?.getString("tag"),
                onDone = { navController.popBackStack() }
            )
        }

        composable(Routes.EDIT_STATION) { backStackEntry ->
            val stationId = backStackEntry.arguments?.getString("stationId")
            AddEditStationScreen(
                viewModel = viewModel,
                stationId = stationId,
                onDone = { navController.popBackStack() }
            )
        }

        composable(Routes.ADD_PLAYLIST) {
            AddEditPlaylistScreen(
                viewModel = viewModel,
                playlistId = null,
                onDone = { navController.popBackStack() }
            )
        }

        composable(Routes.EDIT_PLAYLIST) { backStackEntry ->
            val playlistId = backStackEntry.arguments?.getString("playlistId")
            AddEditPlaylistScreen(
                viewModel = viewModel,
                playlistId = playlistId,
                onDone = { navController.popBackStack() }
            )
        }
    }
}
