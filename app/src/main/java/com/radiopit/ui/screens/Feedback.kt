package com.radiopit.ui.screens

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.radiopit.data.feedback.FeedbackState
import com.radiopit.data.model.FeedbackPrompt
import kotlinx.coroutines.delay

/** The listing, not Play's own review card: Google allows no question of ours anywhere near that one. */
const val PLAY_LISTING_URL = "https://play.google.com/store/apps/details?id=com.radiopit"

private const val MAX_TEXT = 2000
private const val MAX_EMAIL = 254

/**
 * Whether the card may open by itself on this device: not on a TV or in a car, where nobody can
 * type and a driver must not try, and not on a screen too short to spare the room.
 */
@Composable
fun rememberCanAskForFeedback(): Boolean {
    val configuration = LocalConfiguration.current
    val packageManager = LocalContext.current.packageManager
    return remember(configuration) {
        val type = configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        type != Configuration.UI_MODE_TYPE_TELEVISION && type != Configuration.UI_MODE_TYPE_CAR &&
            !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) &&
            !packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) &&
            configuration.screenHeightDp >= 480
    }
}

/** Sits above the player bar, so that nothing in the list moves under a finger when it appears. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeedbackCard(
    prompt: FeedbackPrompt,
    onAnswer: () -> Unit,
    onLater: () -> Unit,
    onNever: () -> Unit,
    modifier: Modifier = Modifier
) {
    // It appears where the + button was. A tap already on its way there must not become an answer.
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(600); armed = true }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.extraLarge,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 12.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp)) {
            Text(prompt.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                prompt.text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // The words come from the server and the letters may be huge: leave the player its room.
                modifier = Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())
            )
            // Wraps instead of squeezing the words on a narrow phone or with large text.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
                TextButton(onClick = { if (armed) onAnswer() }) { Text("Answer", fontWeight = FontWeight.Bold) }
                TextButton(onClick = { if (armed) onLater() }) { Text("Not now") }
                TextButton(onClick = { if (armed) onNever() }) { Text("Don't ask again") }
            }
        }
    }
}

/** The form behind both the card's "Answer" and the menu's "Send feedback". */
@Composable
fun FeedbackDialog(state: FeedbackState, onSend: (text: String, email: String) -> Unit, onDismiss: () -> Unit) {
    // Kept outside the dialog, so that a tap beside it does not lose what was typed.
    var text by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Emptied once per message sent. The effect also runs when the screen is made anew (the phone is
    // turned), so the last message it was emptied for is remembered along with the text.
    var emptiedFor by rememberSaveable { mutableIntStateOf(state.sent) }
    LaunchedEffect(state.sent) {
        if (state.sent == emptiedFor) return@LaunchedEffect
        // Zero is a freshly started app, not a message: what was being written then stays.
        if (state.sent > 0) { text = ""; email = "" }
        emptiedFor = state.sent
    }
    if (!state.formOpen) return

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send feedback") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    "What's missing, or what annoys you? Andris, who makes RadioPit, reads every message.",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(MAX_TEXT) },
                    label = { Text("Your message") },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it.take(MAX_EMAIL) },
                    label = { Text("Email (optional)") },
                    supportingText = { Text("Only if you'd like a reply") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                state.error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSend(text, email) }, enabled = !state.sending) {
                Text(if (state.sending) "Sending…" else "Send")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !state.sending) { Text("Cancel") } }
    )
}
