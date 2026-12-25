package com.radiopit.data.taste

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.radiopit.data.api.aiRequestBody
import com.radiopit.data.model.CreateStationRequest
import com.radiopit.data.model.RadioBrowserStation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun station(name: String, codec: String = "MP3", bitrate: Int = 128, tags: String = "") =
    RadioBrowserStation(
        id = "id-$name", name = name, url = "https://s.test/$name", urlResolved = "https://s.test/$name",
        codec = codec, bitrate = bitrate, tags = tags
    )

class TasteRulesTest {

    /** The playlist names the traffic report matches. */
    @Test
    fun chipLabelsAndTagsAreTheWebPlayersCharacterForCharacter() {
        assertEquals(
            "pop=Pop rock=Rock jazz=Jazz classical=Classical electronic=Electronic dance=Dance " +
                "hiphop=Hip-hop country=Country reggae=Reggae 80s=80s 90s=90s chillout=Chill lofi=Lo-fi news=News",
            TASTE_CHIPS.joinToString(" ") { "${it.tag}=${it.label}" }
        )
        assertEquals("My Picks", TASTE_PLAYLIST)
    }

    @Test
    fun sentenceListsTheLabelsInTapOrder() {
        assertEquals("", tasteSentence(emptyList()))
        assertEquals("I want to listen to Jazz", tasteSentence(listOf("Jazz")))
        assertEquals("I want to listen to Jazz and Rock", tasteSentence(listOf("Jazz", "Rock")))
        assertEquals("I want to listen to Jazz, Rock and Lo-fi", tasteSentence(listOf("Jazz", "Rock", "Lo-fi")))
    }

    @Test
    fun chipsWriteTheSentenceAndUnwriteIt() {
        val both = TastePicks().toggle("jazz").toggle("rock")
        assertEquals("I want to listen to Jazz and Rock", both.text)
        assertEquals(both.text, both.built)
        assertEquals("", both.toggle("jazz").toggle("rock").text)
    }

    @Test
    fun aChipTappedLaterDoesNotOverwriteTypedWords() {
        val picks = TastePicks().type("only my words").toggle("jazz")
        assertEquals("only my words", picks.text)
        assertEquals(listOf("Jazz"), picks.labels)
    }

    @Test
    fun theTextStopsAtTheServersLimit() {
        assertEquals(200, TastePicks().type("a".repeat(500)).text.length)
    }

    @Test
    fun otherSpellingsCountAndMyCountryDoesNot() {
        listOf(
            "hip hop and lofi" to "Hip-hop", "hip hop and lofi" to "Lo-fi", "HIPHOP" to "Hip-hop",
            "chillout evenings" to "Chill", "chill out" to "Chill", "some country" to "Country",
            "the country music" to "Country", "80s hits" to "80s"
        ).forEach { (text, label) -> assertTrue("$label not heard in \"$text\"", tasteMentions(text, label)) }
        listOf(
            "best stations from my country" to "Country", "popular things" to "Pop",
            "rockabilly" to "Rock", "synth-pop" to "Pop", "1980s" to "80s"
        ).forEach { (text, label) -> assertFalse("$label heard in \"$text\"", tasteMentions(text, label)) }
    }

    @Test
    fun typedGenresLightTheirChipsWithoutRewritingTheSentence() {
        val picks = TastePicks().type("some rock and jazz ").lightTyped()
        assertEquals(listOf("Rock", "Jazz"), picks.labels)
        assertEquals("some rock and jazz ", picks.text)
    }

    @Test
    fun aChipSwitchedOffStaysOffAlthoughTheWordsStillNameIt() {
        val picks = TastePicks().type("rock and jazz").lightTyped().toggle("jazz").lightTyped()
        assertEquals(listOf("Rock"), picks.labels)
    }

    @Test
    fun aGenreRewrittenOutOfTheSentenceIsDropped() {
        val picks = TastePicks().type("some rock").lightTyped().type("jazz from Latvia").lightTyped()
        assertEquals(listOf("Jazz"), picks.labels)
        // It was not the user's doing, so naming it again lights it again.
        assertEquals(listOf("Jazz", "Rock"), picks.type("jazz and rock").lightTyped().labels)
    }

    @Test
    fun aTappedChipStaysWhenTheWordsDoNotNameIt() {
        val picks = TastePicks().toggle("news").type("something calm").lightTyped()
        assertEquals(listOf("News"), picks.labels)
    }

    @Test
    fun aChipMissingFromTheSentenceStillReachesAskAi() {
        assertEquals("jazz from Latvia. Also: Rock", tasteQuery("jazz from Latvia", listOf("Jazz", "Rock")))
        assertEquals("jazz", tasteQuery("jazz", listOf("Jazz")))
        assertEquals(200, tasteQuery("a".repeat(199), listOf("Rock")).length)
    }

    @Test
    fun aChipSearchIsTheDirectoryByVotesWithoutBrokenStreams() {
        assertEquals(
            mapOf("tagList" to "hiphop", "order" to "votes", "reverse" to "true", "hidebroken" to "true", "limit" to "30"),
            tasteSearchParams("hiphop")
        )
    }

    @Test
    fun eightPerGenreAndAStationGoesUnderTheFirstChipThatFindsIt() {
        val jazz = (1..10).map { station("jazz$it") }
        val rock = listOf(station("jazz1"), station("jazz9"), station("mine"), station("ai"), station("rock1"))
        val lists = tasteCatalogueLists(
            found = listOf(jazz, rock),
            have = listOf(station("ai")),
            libraryUrls = setOf("https://s.test/mine")
        )
        assertEquals((1..8).map { "jazz$it" }, lists[0].map { it.name })
        // jazz9 was not offered under Jazz, so it is still free for Rock.
        assertEquals(listOf("jazz9", "rock1"), lists[1].map { it.name })
    }

    @Test
    fun aStationWithNoAddressIsNotOffered() {
        val none = RadioBrowserStation(id = "x", name = "none")
        assertEquals(listOf(emptyList<RadioBrowserStation>()), tasteCatalogueLists(listOf(listOf(none)), emptyList(), emptySet()))
        assertTrue(tasteAiMatches(listOf(none), emptySet()).isEmpty())
    }

    @Test
    fun aiPicksInTheLibraryOrRepeatedAreNotOffered() {
        val picks = listOf(station("a"), station("b"), station("a"))
        assertEquals(listOf("a"), tasteAiMatches(picks, setOf("https://s.test/b")).map { it.name })
    }

    @Test
    fun matchesKeepAGroupOfTheirOwnAheadOfTheGenres() {
        val groups = tasteGroups(
            labels = listOf("Jazz", "Rock"),
            lists = listOf(emptyList(), listOf(station("r"))),
            matched = listOf(station("m"))
        )
        assertEquals(listOf("My Picks", "Rock"), groups.map { it.name })
    }

    private fun json(body: Any): JsonObject = Gson().toJsonTree(body).asJsonObject

    @Test
    fun aPickedStationIsSentAsAutoAddedWithItsStreamInfo() {
        val body = json(tasteStationRequest(station("a", codec = "FLAC", bitrate = 0), "p1"))
        assertTrue(body.get("autoAdded").asBoolean)
        assertTrue(body.get("lossless").asBoolean)
        assertEquals("FLAC", body.get("codec").asString)
        assertEquals("p1", body.get("playlistId").asString)
        assertEquals("https://s.test/a", body.get("url").asString)
        assertFalse("0 kbps is not a bitrate", body.has("bitrate"))
        assertFalse("no logo", body.has("iconUrl"))
    }

    @Test
    fun noOtherCreateRequestSendsAutoAdded() {
        assertFalse(json(CreateStationRequest("a", "https://s.test/a")).has("autoAdded"))
    }

    @Test
    fun thePickersAskAiBodyIsCatalogueOnly() {
        assertEquals(
            """{"query":"calm jazz","client":"android","web":false,"max":16}""",
            aiRequestBody("calm jazz", web = false, max = TASTE_AI_MAX).toString()
        )
    }

    @Test
    fun theAskAiTabsBodyIsUnchanged() {
        assertEquals("""{"query":"calm jazz","client":"android"}""", aiRequestBody("calm jazz").toString())
    }
}
