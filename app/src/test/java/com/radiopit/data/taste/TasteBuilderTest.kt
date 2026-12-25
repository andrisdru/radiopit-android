package com.radiopit.data.taste

import com.radiopit.data.api.AiEvent
import com.radiopit.data.model.CreateStationRequest
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.model.Station
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A stand-in library, directory and Ask AI; everything it is asked for is written down. */
private class FakeBackend : TasteBackend {
    var aiAvailable = true
    var aiEvents = listOf<AiEvent>(AiEvent.Result(listOf(station("ai-pick")), ""))
    var aiHangs = false
    var aiCancelled = false
    var directoryDown = false
    var playlistsFail = false
    var deleteFails = false
    val failing = mutableSetOf<String>() // station names the server refuses
    val playlists = linkedMapOf<String, String>() // name to id
    val library = mutableSetOf<String>()

    val queries = mutableListOf<String>()
    val searched = mutableListOf<String>()
    val created = mutableListOf<CreateStationRequest>()
    val deleted = mutableListOf<String>()
    val played = mutableListOf<Station>()
    val adopted = mutableListOf<Station>()
    var changes = 0
    var createGate: CompletableDeferred<Unit>? = null
    var playlistGate: CompletableDeferred<Unit>? = null

    override suspend fun isAiAvailable() = aiAvailable

    override fun askAi(query: String): Flow<AiEvent> = flow {
        queries += query
        if (aiHangs) try {
            awaitCancellation()
        } finally {
            aiCancelled = true
        }
        aiEvents.forEach { emit(it) }
    }

    override suspend fun searchDirectory(params: Map<String, String>): List<RadioBrowserStation> {
        val tag = params.getValue("tagList")
        searched += tag
        if (directoryDown) error("down")
        return listOf(station("$tag-one"), station("$tag-two"), station("shared"))
    }

    override fun libraryUrls() = library

    override fun playlistId(name: String) = playlists[name]

    override suspend fun createPlaylist(name: String): String? {
        playlistGate?.await()
        if (playlistsFail) return null
        return "id-$name".also { playlists[name] = it }
    }

    override suspend fun createStation(request: CreateStationRequest): Station? {
        createGate?.await()
        if (request.name in failing) return null
        created += request
        return Station(id = "s-${request.name}", name = request.name, url = request.url, playlistId = request.playlistId)
    }

    override suspend fun deletePlaylistIfEmpty(id: String) {
        deleted += id
        if (!deleteFails) playlists.values.remove(id)
    }

    override fun play(station: Station) {
        played += station
    }

    override fun adopt(saved: Station) {
        adopted += saved
    }

    override fun libraryChanged() {
        changes++
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TasteBuilderTest {

    private val backend = FakeBackend()

    private fun TestScope.opened(): TasteBuilder = TasteBuilder(this, backend).also {
        it.open()
        advanceUntilIdle()
    }

    private fun TestScope.find(taste: TasteBuilder) {
        taste.find()
        advanceUntilIdle()
    }

    private fun TestScope.add(taste: TasteBuilder) {
        taste.addAndPlay()
        advanceUntilIdle()
    }

    private fun TasteBuilder.groupNames() = state.value.groups.map { it.name }
    private fun inList(name: String) = backend.created.filter { it.playlistId == "id-$name" }.map { it.name }

    @Test
    fun onlyANewAccountIsWelcomedAndOnce() {
        val gate = WelcomeGate()
        assertFalse("signing in with a key", gate.take())
        gate.accountCreated()
        assertTrue(gate.take())
        assertFalse(gate.take())
        gate.accountCreated()
        gate.cancel() // a share link
        assertFalse(gate.take())
    }

    @Test
    fun chipsAreAnsweredFromTheDirectoryNotTheAi() = runTest {
        val taste = opened()
        taste.toggleChip("jazz")
        taste.toggleChip("rock")
        find(taste)
        assertEquals(listOf("jazz", "rock"), backend.searched)
        assertTrue(backend.queries.isEmpty())
        assertEquals(listOf("Jazz", "Rock"), taste.groupNames())
        assertEquals("'shared' is offered under one chip only", 5, taste.state.value.selected.size)
        assertEquals("", taste.state.value.status)
    }

    @Test
    fun nothingChosenAsksForAChoice() = runTest {
        val taste = opened()
        find(taste)
        assertEquals("Tap at least one thing you like.", taste.state.value.status)
        assertTrue(backend.searched.isEmpty())
    }

    @Test
    fun aTypedSentenceGoesToAskAiAndItsMatchesAreMyPicks() = runTest {
        val taste = opened()
        taste.type("something calm for a rainy night")
        find(taste)
        assertEquals(listOf("something calm for a rainy night"), backend.queries)
        assertEquals(listOf("My Picks"), taste.groupNames())
        assertEquals(1, taste.state.value.selected.size)
    }

    @Test
    fun aTypedGenreGetsAGroupOfItsOwnBesideTheMatches() = runTest {
        val taste = opened()
        taste.type("some Rock and popular things from Latvia")
        find(taste)
        assertEquals(listOf("rock"), backend.searched)
        assertEquals(listOf("My Picks", "Rock"), taste.groupNames())
    }

    @Test
    fun withAskAiOffTheFieldIsLockedAndChipsStillWork() = runTest {
        backend.aiAvailable = false
        val taste = opened()
        taste.type("ignored")
        assertEquals("", taste.state.value.picks.text)
        taste.toggleChip("jazz")
        find(taste)
        assertTrue(backend.queries.isEmpty())
        assertEquals(listOf("Jazz"), taste.groupNames())
    }

    @Test
    fun aiRefusingFallsBackToTheChips() = runTest {
        backend.aiEvents = listOf(AiEvent.Progress("Thinking"), AiEvent.Failed("AI search is busy."))
        val taste = opened()
        taste.toggleChip("jazz")
        taste.type("something slow")
        find(taste)
        assertEquals(listOf("Jazz"), taste.groupNames())
        assertEquals("AI search is busy. These are from your chips.", taste.state.value.status)
    }

    @Test
    fun aiRefusingWithNoChipSaysWhy() = runTest {
        backend.aiEvents = listOf(AiEvent.Result(emptyList(), "Nothing like that here."))
        val taste = opened()
        taste.type("something slow")
        find(taste)
        assertEquals("Nothing like that here.", taste.state.value.status)
        assertFalse(taste.state.value.searching)
        assertTrue(taste.state.value.groups.isEmpty())
    }

    @Test
    fun anAiPickAlreadyInTheLibraryIsNotOfferedAgain() = runTest {
        backend.library += "https://s.test/ai-pick"
        val taste = opened()
        taste.type("something")
        find(taste)
        assertTrue(taste.state.value.groups.isEmpty())
        assertEquals("You already have what matched.", taste.state.value.status)
    }

    @Test
    fun aDeadDirectoryKeepsWhatTheAiFound() = runTest {
        backend.directoryDown = true
        val taste = opened()
        taste.type("some rock")
        find(taste)
        assertEquals(listOf("My Picks"), taste.groupNames())
    }

    @Test
    fun aDeadDirectoryWithNothingElseSaysSo() = runTest {
        backend.directoryDown = true
        val taste = opened()
        taste.toggleChip("rock")
        find(taste)
        assertEquals("Couldn't load stations. Check your connection and try again.", taste.state.value.status)
        assertFalse(taste.state.value.searching)
    }

    @Test
    fun aGroupBoxTicksAndUnticksItsWholeGroup() = runTest {
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        val group = taste.state.value.groups.single()
        taste.setGroupSelected(group, false)
        assertTrue(taste.state.value.selected.isEmpty())
        add(taste)
        assertTrue("nothing ticked, nothing added", backend.created.isEmpty())
        taste.setSelected("https://s.test/jazz-two", true)
        add(taste)
        assertEquals(listOf("jazz-two"), backend.created.map { it.name })
    }

    @Test
    fun eachGroupBecomesAPlaylistAndTheFirstStationPlaysAtOnce() = runTest {
        val taste = opened()
        taste.toggleChip("jazz")
        taste.toggleChip("rock")
        find(taste)
        backend.createGate = CompletableDeferred()
        taste.addAndPlay()
        assertEquals("playing before anything is saved", "jazz-one", backend.played.single().name)
        backend.createGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("Jazz", "Rock"), backend.playlists.keys.toList())
        assertEquals(listOf("jazz-one", "jazz-two", "shared"), inList("Jazz"))
        assertEquals(listOf("rock-one", "rock-two"), inList("Rock"))
        assertTrue(backend.created.all { it.autoAdded == true })
        assertEquals("s-jazz-one", backend.adopted.first().id)
        assertEquals(1, backend.changes)
        assertFalse(taste.state.value.open)
    }

    @Test
    fun aPlaylistOfTheSameNameIsReused() = runTest {
        backend.playlists["Jazz"] = "old"
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        add(taste)
        assertEquals(listOf("old"), backend.created.map { it.playlistId }.distinct())
        assertTrue(backend.deleted.isEmpty())
    }

    @Test
    fun aPlaylistThatCannotBeMadeStillGetsTheStationsAdded() = runTest {
        backend.playlistsFail = true
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        add(taste)
        assertEquals(3, backend.created.size)
        assertTrue(backend.created.all { it.playlistId == null })
    }

    @Test
    fun oneBadStationDoesNotLoseTheRest() = runTest {
        backend.failing += "jazz-one"
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        add(taste)
        assertEquals(listOf("jazz-two", "shared"), inList("Jazz"))
        assertFalse(taste.state.value.open)
    }

    @Test
    fun whenNothingCanBeSavedNoEmptyPlaylistIsLeftAndThePickerStays() = runTest {
        backend.failing += listOf("jazz-one", "jazz-two", "shared")
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        add(taste)
        assertEquals(listOf("id-Jazz"), backend.deleted)
        assertTrue(taste.state.value.open)
        assertFalse(taste.state.value.adding)
        assertEquals("Couldn't add the stations. Try again.", taste.state.value.status)
        assertEquals(0, backend.changes)
    }

    @Test
    fun anEmptyPlaylistWhoseCleanUpFailedIsTriedAgainOnARetry() = runTest {
        backend.failing += listOf("jazz-one", "jazz-two", "shared")
        backend.deleteFails = true
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        add(taste)
        backend.deleteFails = false
        add(taste)
        assertEquals(listOf("id-Jazz", "id-Jazz"), backend.deleted)
        assertTrue(backend.playlists.isEmpty())
    }

    @Test
    fun aSecondPressWhileSavingAddsNothingTwice() = runTest {
        val taste = opened()
        taste.toggleChip("jazz")
        find(taste)
        taste.addAndPlay()
        taste.addAndPlay()
        advanceUntilIdle()
        assertEquals(3, backend.created.size)
        assertEquals(1, backend.played.size)
    }

    @Test
    fun dismissedWhileAPlaylistIsBeingMadeLeavesNoEmptyPlaylist() = runTest {
        val taste = opened()
        taste.toggleChip("jazz")
        taste.toggleChip("rock")
        find(taste)
        backend.playlistGate = CompletableDeferred()
        add(taste)
        taste.dismiss()
        backend.playlistGate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(backend.created.isEmpty())
        assertEquals(listOf("id-Jazz"), backend.deleted)
        assertTrue(backend.playlists.isEmpty())
    }

    @Test
    fun dismissedWhileSavingFinishesTheRequestAndAddsNoMore() = runTest {
        val taste = opened()
        taste.toggleChip("jazz")
        taste.toggleChip("rock")
        find(taste)
        backend.createGate = CompletableDeferred()
        add(taste)
        taste.dismiss()
        backend.createGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("jazz-one"), backend.created.map { it.name })
        assertEquals(listOf("Jazz"), backend.playlists.keys.toList())
        assertTrue(backend.deleted.isEmpty())
        assertFalse(taste.state.value.open)
    }

    @Test
    fun skipCancelsARunningAiSearchAndAddsNothing() = runTest {
        backend.aiHangs = true
        val taste = opened()
        taste.type("something")
        find(taste)
        assertTrue(taste.state.value.searching)
        taste.dismiss()
        advanceUntilIdle()
        assertTrue(backend.aiCancelled)
        assertEquals(TasteState(), taste.state.value)
        assertTrue(backend.created.isEmpty())
    }

    @Test
    fun aSecondFindDoesNotRestartAPaidRun() = runTest {
        backend.aiHangs = true
        val taste = opened()
        taste.type("something")
        find(taste)
        find(taste)
        assertEquals(1, backend.queries.size)
        taste.dismiss()
    }
}
