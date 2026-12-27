package com.radiopit.data.feedback

import com.radiopit.data.model.FeedbackPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the prompter needs from the app. RadioViewModel provides it; tests provide a fake. */
interface FeedbackBackend {
    /** Whether to ask this account, and in what words. */
    suspend fun prompt(): Result<FeedbackPrompt>

    /** Tells the server the card was "shown" or that the answer is "never". */
    suspend fun answer(answer: String): Result<Unit>

    /** A failure's message is what to tell the person who wrote it. */
    suspend fun send(text: String, email: String, via: String): Result<Unit>
}

data class FeedbackState(
    /** Enough radio with the app on screen: the home screen may ask as soon as nothing is in the way. */
    val due: Boolean = false,
    /** The card on the home screen, in the server's words. */
    val card: FeedbackPrompt? = null,
    val formOpen: Boolean = false,
    val sending: Boolean = false,
    val error: String? = null,
    /** Counts messages sent, so the form can clear its fields. */
    val sent: Int = 0
)

private const val LISTEN_MS = 3 * 60_000L

/**
 * "What do you think of RadioPit?", asked of people who have used it for a while. Who that is, how
 * often they are asked and in what words is decided by the server, the same for the web player,
 * this app and RadioPit Desktop. The app's part is choosing a moment that disturbs nobody.
 *
 * [scope] must run on one thread (viewModelScope does), so the fields below go unguarded.
 */
class FeedbackPrompter(private val scope: CoroutineScope, private val backend: FeedbackBackend) {

    private val _state = MutableStateFlow(FeedbackState())
    val state = _state.asStateFlow()

    private var listenedMs = 0L
    private var via = VIA_MENU

    /** The server is asked once per app start, whatever it answers. */
    private var asked = false
    private var askJob: Job? = null
    private var sendJob: Job? = null

    /** [ms] more of radio playing while the app was on screen. */
    fun listened(ms: Long) {
        if (asked) return
        listenedMs += ms
        if (listenedMs >= LISTEN_MS) _state.update { it.copy(due = true) }
    }

    /** The home screen is showing and free. */
    fun ask() {
        if (asked || !_state.value.due) return
        asked = true
        _state.update { it.copy(due = false) }
        askJob = scope.launch {
            // No network, or a server that does not know the question, is a no.
            val prompt = backend.prompt().getOrNull()?.takeIf { it.show } ?: return@launch
            // Saved before the card appears: if it cannot be, the next start would ask all over
            // again, so then it is better not to ask at all.
            if (backend.answer("shown").isFailure) return@launch
            if (!_state.value.formOpen) _state.update { it.copy(card = prompt) }
        }
    }

    /** "Not now". The server already knows it was shown, so there is nothing to tell it. */
    fun later() = _state.update { it.copy(card = null) }

    fun never() {
        later()
        scope.launch { backend.answer("never") }
    }

    fun openForm(via: String) {
        this.via = via
        // Someone writing from the menu is not to be asked the same thing a minute later.
        asked = true
        _state.update { it.copy(due = false, card = null, formOpen = true, error = null) }
    }

    /** Not while a message is on its way: a failure would go unseen, and "Cancel" would not be true. */
    fun closeForm() {
        if (!_state.value.sending) _state.update { it.copy(formOpen = false, error = null) }
    }

    /** [onSent] runs once the message is saved. */
    fun send(text: String, email: String, onSent: () -> Unit) {
        if (_state.value.sending) return
        if (text.isBlank()) {
            _state.update { it.copy(error = "Write a few words first.") }
            return
        }
        _state.update { it.copy(sending = true, error = null) }
        sendJob = scope.launch {
            val result = backend.send(text, email.trim(), via)
            _state.update {
                if (result.isFailure) it.copy(sending = false, error = result.exceptionOrNull()?.message)
                else it.copy(sending = false, formOpen = false, sent = it.sent + 1)
            }
            if (result.isSuccess) onSent()
        }
    }

    /** Logged out: the next account starts from nothing. */
    fun reset() {
        askJob?.cancel()
        sendJob?.cancel()
        asked = false
        listenedMs = 0
        _state.value = FeedbackState()
    }

    companion object {
        const val VIA_CARD = "card"
        const val VIA_MENU = "menu"
    }
}
