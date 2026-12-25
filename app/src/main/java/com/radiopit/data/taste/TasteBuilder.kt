package com.radiopit.data.taste

import com.radiopit.data.api.AiEvent
import com.radiopit.data.model.CreateStationRequest
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.model.Station
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the picker needs from the app. RadioViewModel provides it; tests provide a fake. */
interface TasteBackend {
    /** False when Ask AI is off or cannot be asked. */
    suspend fun isAiAvailable(): Boolean

    /** A catalogue-only Ask AI run; cancelling the collector cancels the call. */
    fun askAi(query: String): Flow<AiEvent>

    /** Throws when the directory cannot be asked. */
    suspend fun searchDirectory(params: Map<String, String>): List<RadioBrowserStation>

    fun libraryUrls(): Set<String>

    /** The id of the playlist called [name], if there is one. */
    fun playlistId(name: String): String?

    /** The new playlist's id, or null if it could not be made. */
    suspend fun createPlaylist(name: String): String?

    /** The saved station, or null if it could not be saved. */
    suspend fun createStation(request: CreateStationRequest): Station?

    /** Removes a playlist that ended up with no station in it. */
    suspend fun deletePlaylistIfEmpty(id: String)

    /** Starts [station], which is not saved yet (blank id). */
    fun play(station: Station)

    /** If [saved] is the unsaved station now playing, carry on under its library entry. */
    fun adopt(saved: Station)

    fun libraryChanged()
}

/**
 * The picker is for an account this app has just created, and nobody else: not a sign-in with an
 * existing key, and not someone who arrived by a share link and is importing a playlist.
 */
class WelcomeGate {
    private var due = false

    fun accountCreated() {
        due = true
    }

    fun cancel() {
        due = false
    }

    /** True once per new account. */
    fun take(): Boolean = due.also { due = false }
}

data class TasteState(
    val open: Boolean = false,
    val picks: TastePicks = TastePicks(),
    val aiAvailable: Boolean = false,
    val searching: Boolean = false,
    val adding: Boolean = false,
    val status: String = "",
    val groups: List<TasteGroup> = emptyList(),
    /** [streamUrl]s of the ticked stations. */
    val selected: Set<String> = emptySet()
)

private const val NO_CHOICE = "Tap at least one thing you like."
private const val LOOKING = "Looking for stations…"
private const val NOTHING_NEW = "Nothing new matched. Try other choices."
private const val HAVE_IT = "You already have what matched."
private const val AI_UNAVAILABLE = "AI search is unavailable"
private const val AI_NO_ANSWER = "AI search ended without an answer."
private const val AI_NO_MATCH = "Nothing matched. Try other words."
private const val DIRECTORY_ERROR = "Couldn't load stations. Check your connection and try again."
private const val ADD_ERROR = "Couldn't add the stations. Try again."

private class AiProblem(message: String) : Exception(message)

private data class Found(val groups: List<TasteGroup>, val status: String)

/**
 * The picker's state and what its buttons do. [scope] must run on one thread (viewModelScope does),
 * which is what lets the fields below go unguarded.
 */
class TasteBuilder(private val scope: CoroutineScope, private val backend: TasteBackend) {

    private val _state = MutableStateFlow(TasteState())
    val state = _state.asStateFlow()

    private var aiCheckJob: Job? = null
    private var searchJob: Job? = null

    /** The save in progress. Closing the picker drops it, and the loop then adds no more. */
    private var addRun: Any? = null

    /**
     * Playlists this picker made. One whose clean-up failed is "existing" on a retry, and is still
     * ours to remove if it stays empty.
     */
    private val made = mutableSetOf<String>()

    fun open() {
        dismiss()
        made.clear()
        _state.value = TasteState(open = true)
        // Only a server with Ask AI on can read a sentence; until it says so, chips only.
        aiCheckJob = scope.launch {
            val available = backend.isAiAvailable()
            _state.update { it.copy(aiAvailable = available) }
        }
    }

    /** Skip, close or back. */
    fun dismiss() {
        aiCheckJob?.cancel()
        searchJob?.cancel() // a run nobody is waiting for still costs money
        aiCheckJob = null
        searchJob = null
        // Not a cancel: a request already on its way finishes, so its result is not lost track of.
        addRun = null
        _state.value = TasteState()
    }

    fun toggleChip(tag: String) {
        _state.update { if (it.open) it.copy(picks = it.picks.toggle(tag)) else it }
    }

    fun type(words: String) {
        _state.update { if (it.open && it.aiAvailable) it.copy(picks = it.picks.type(words)) else it }
    }

    fun setSelected(url: String, on: Boolean) {
        _state.update {
            if (it.adding) it else it.copy(selected = if (on) it.selected + url else it.selected - url)
        }
    }

    fun setGroupSelected(group: TasteGroup, on: Boolean) {
        val urls = group.stations.map { it.streamUrl }.toSet()
        _state.update {
            if (it.adding) it else it.copy(selected = if (on) it.selected + urls else it.selected - urls)
        }
    }

    /** Chips alone are answered from the directory; a sentence the user typed goes to Ask AI. */
    fun find() {
        val now = _state.value
        if (!now.open || now.searching || now.adding) return
        val query = now.picks.text.trim()
        val ai = query.isNotEmpty() && query != now.picks.built && now.aiAvailable
        val picks = if (ai) now.picks.lightTyped() else now.picks
        if (!ai && picks.tags.isEmpty()) {
            _state.value = now.copy(status = NO_CHOICE)
            return
        }
        _state.value = now.copy(
            picks = picks, searching = true, status = LOOKING,
            groups = emptyList(), selected = emptySet()
        )
        val sentence = if (ai) tasteQuery(query, picks.labels) else null
        searchJob = scope.launch {
            try {
                val found = search(sentence, picks.tags, picks.labels)
                _state.update { state ->
                    state.copy(
                        searching = false,
                        status = found.status,
                        groups = found.groups,
                        selected = found.groups.flatMapTo(mutableSetOf()) { g -> g.stations.map { it.streamUrl } }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiProblem) {
                _state.update { it.copy(searching = false, status = e.message.orEmpty()) }
            } catch (_: Exception) {
                _state.update { it.copy(searching = false, status = DIRECTORY_ERROR) }
            }
        }
    }

    private suspend fun search(sentence: String?, tags: List<String>, labels: List<String>): Found {
        var matched: List<RadioBrowserStation>? = null // what Ask AI found for the typed words
        var problem = ""
        if (sentence != null) {
            try {
                matched = tasteAiMatches(askAi(sentence), backend.libraryUrls()).ifEmpty { null }
                if (matched == null) problem = HAVE_IT
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = e as? AiProblem ?: AiProblem(AI_UNAVAILABLE)
                // Busy, out of budget or no match: the chips still say what they like.
                if (tags.isEmpty()) throw failure
                problem = failure.message.orEmpty()
            }
        }
        // Then each chip's own stations. A failure here must not lose what the AI found.
        var lists = emptyList<List<RadioBrowserStation>>()
        if (tags.isNotEmpty()) {
            try {
                val found = coroutineScope {
                    tags.map { async { backend.searchDirectory(tasteSearchParams(it)) } }.awaitAll()
                }
                lists = tasteCatalogueLists(found, matched.orEmpty(), backend.libraryUrls())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (matched == null) throw e
            }
        }
        val groups = tasteGroups(labels, lists, matched)
        val status = when {
            groups.isEmpty() -> problem.ifEmpty { NOTHING_NEW }
            problem.isNotEmpty() -> "$problem These are from your chips."
            else -> ""
        }
        return Found(groups, status)
    }

    private suspend fun askAi(sentence: String): List<RadioBrowserStation> {
        var picks = emptyList<RadioBrowserStation>()
        var problem = AI_NO_ANSWER
        backend.askAi(sentence).collect { event ->
            when (event) {
                is AiEvent.Progress -> _state.update { it.copy(status = event.text) }
                is AiEvent.Result -> {
                    picks = event.picks
                    problem = event.message.ifBlank { AI_NO_MATCH }
                }
                is AiEvent.Failed -> problem = event.message
            }
        }
        return picks.ifEmpty { throw AiProblem(problem) }
    }

    /**
     * One playlist per group (one of the same name is reused), each station saved with its stream
     * info, the first one started straight away. A station that fails is skipped.
     */
    fun addAndPlay() {
        val now = _state.value
        if (now.adding) return
        val chosen = now.groups
            .map { g -> g.copy(stations = g.stations.filter { it.streamUrl in now.selected }) }
            .filter { it.stations.isNotEmpty() }
        if (chosen.isEmpty()) return
        val total = chosen.sumOf { it.stations.size }
        val run = Any()
        addRun = run
        _state.value = now.copy(adding = true)

        // Play before saving anything, so there is sound while the library is being built.
        val top = chosen.first().stations.first()
        backend.play(Station(name = top.name, url = top.streamUrl, iconUrl = top.favicon.ifBlank { null }))

        scope.launch {
            var added = 0
            var done = 0
            for (group in chosen) {
                if (addRun !== run) break // closed: add no more
                val existing = backend.playlistId(group.name)
                val playlistId = existing ?: backend.createPlaylist(group.name)?.also { made += it }
                var saved = 0
                for (station in group.stations) {
                    if (addRun !== run) break
                    done++
                    _state.update { it.copy(status = "Adding $done of $total…") }
                    val created = backend.createStation(tasteStationRequest(station, playlistId)) ?: continue
                    saved++
                    added++
                    backend.adopt(created)
                }
                // Closed or every station failed: don't leave an empty playlist behind.
                if (saved == 0 && playlistId != null && playlistId in made) {
                    backend.deletePlaylistIfEmpty(playlistId)
                }
            }
            if (added > 0) backend.libraryChanged()
            if (addRun !== run) return@launch
            addRun = null
            if (added == 0) _state.update { it.copy(adding = false, status = ADD_ERROR) }
            else dismiss()
        }
    }
}
