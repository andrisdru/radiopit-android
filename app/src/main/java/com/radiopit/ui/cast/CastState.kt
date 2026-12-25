package com.radiopit.ui.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener

/** Whether a Cast session is live, and the device it is playing on. */
data class CastState(val isCasting: Boolean = false, val deviceName: String? = null)

/**
 * Observes the Cast session for as long as the caller is composed.
 *
 * Two screens now need to know whether audio is coming out of this device or a TV — the home
 * screen's player bar and the Now Playing screen, which both swap their transport controls for a
 * "stop casting" button. A second copy of this listener would be a second answer to the same
 * question, drifting the first time one of them gained a case the other lacked.
 *
 * `CastContext.getSharedInstance` throws when Play Services is missing or too old, which is an
 * ordinary state on some head units and every de-Googled device — it is caught, and the caller
 * simply never sees a cast session.
 *
 * @param onSessionStarted fired when the *user* starts a session from the Cast button, so the
 *   caller can hand the current station over. Deliberately not fired on resume: an already-running
 *   session is playing something, and re-casting would restart it.
 */
@Composable
fun rememberCastState(onSessionStarted: () -> Unit = {}): CastState {
    val context = LocalContext.current
    var state by remember { mutableStateOf(CastState()) }
    // The effect keys on Unit so the listener survives recomposition; without this the lambda it
    // captured would be the one from the composition that happened to register it.
    val currentOnStarted by rememberUpdatedState(onSessionStarted)

    DisposableEffect(Unit) {
        val sessionManager = try {
            CastContext.getSharedInstance(context).sessionManager
        } catch (_: Exception) {
            null
        }

        // Reflect a session that was already running when this screen opened.
        sessionManager?.currentCastSession?.let { session ->
            state = CastState(true, session.castDevice?.friendlyName)
        }

        val listener = object : SessionManagerListener<CastSession> {
            override fun onSessionStarting(session: CastSession) {}
            override fun onSessionStarted(session: CastSession, sessionId: String) {
                state = CastState(true, session.castDevice?.friendlyName)
                currentOnStarted()
            }
            override fun onSessionStartFailed(session: CastSession, error: Int) {}
            override fun onSessionResuming(session: CastSession, sessionId: String) {}
            override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                state = CastState(true, session.castDevice?.friendlyName)
            }
            override fun onSessionResumeFailed(session: CastSession, error: Int) {}
            override fun onSessionSuspended(session: CastSession, reason: Int) {
                // Suspended is a dropped connection, not a finished session: keep the device name
                // so the UI can still say who it was talking to if it comes back.
                state = state.copy(isCasting = false)
            }
            override fun onSessionEnding(session: CastSession) {}
            override fun onSessionEnded(session: CastSession, error: Int) {
                state = CastState()
            }
        }

        sessionManager?.addSessionManagerListener(listener, CastSession::class.java)
        onDispose {
            sessionManager?.removeSessionManagerListener(listener, CastSession::class.java)
        }
    }

    return state
}
