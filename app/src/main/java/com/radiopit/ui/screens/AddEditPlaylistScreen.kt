package com.radiopit.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.radiopit.ui.viewmodel.RadioViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEditPlaylistScreen(
    viewModel: RadioViewModel,
    playlistId: String?,
    onDone: () -> Unit
) {
    val playlists by viewModel.playlists.collectAsState()
    val existingPlaylist = remember(playlistId, playlists) {
        playlistId?.let { id -> playlists.find { it.id == id } }
    }

    var name by remember(existingPlaylist) { mutableStateOf(existingPlaylist?.name ?: "") }
    var nameError by remember { mutableStateOf(false) }
    val isEditing = existingPlaylist != null

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isEditing) "Edit Playlist" else "New Playlist") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it; nameError = false },
                label = { Text("Playlist Name") },
                placeholder = { Text("e.g. Favorites") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = nameError,
                supportingText = if (nameError) ({ Text("Name is required") }) else null
            )

            Spacer(modifier = Modifier.weight(1f))

            Button(
                onClick = {
                    nameError = name.isBlank()
                    if (nameError) return@Button

                    if (isEditing) {
                        viewModel.updatePlaylist(existingPlaylist!!.id, name.trim())
                    } else {
                        viewModel.addPlaylist(name.trim())
                    }
                    onDone()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (isEditing) "Save Changes" else "Create Playlist")
            }
        }
    }
}
