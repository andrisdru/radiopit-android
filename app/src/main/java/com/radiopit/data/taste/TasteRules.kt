package com.radiopit.data.taste

import com.radiopit.data.model.CreateStationRequest
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.util.isLossless

// The rules of the first-run genre picker ("What do you like to hear?"), kept in step with the web
// player's (`openTasteBuilder` to `tasteAddAndPlay` in web/public/app.js, stated as tests in
// tests/web-welcome.test.js). No Android types here, so all of it runs in unit tests.

/** A genre chip: [tag] is what the directory is asked for, [label] what is shown. */
data class TasteChip(val tag: String, val label: String)

// Copy of the chips in web/public/index.html. A label becomes a playlist name that syncs across
// devices and that the traffic report matches exactly, so a change here is a change there.
val TASTE_CHIPS = listOf(
    TasteChip("pop", "Pop"),
    TasteChip("rock", "Rock"),
    TasteChip("jazz", "Jazz"),
    TasteChip("classical", "Classical"),
    TasteChip("electronic", "Electronic"),
    TasteChip("dance", "Dance"),
    TasteChip("hiphop", "Hip-hop"),
    TasteChip("country", "Country"),
    TasteChip("reggae", "Reggae"),
    TasteChip("80s", "80s"),
    TasteChip("90s", "90s"),
    TasteChip("chillout", "Chill"),
    TasteChip("lofi", "Lo-fi"),
    TasteChip("news", "News")
)

/** Offered under each chosen chip. */
const val TASTE_PER_GENRE = 8

/** Asked of the directory, to spare for duplicates. */
const val TASTE_PER_TAG = 30

/** Asked of Ask AI for typed words. */
const val TASTE_AI_MAX = 16

/** The playlist the typed words' matches go to. */
const val TASTE_PLAYLIST = "My Picks"

/** The server's limit on a query, and so the text field's. */
const val TASTE_MAX_QUERY = 200

/** Stations offered under one heading, to become a playlist of that [name]. */
data class TasteGroup(val name: String, val stations: List<RadioBrowserStation>)

/**
 * The chips and the sentence. Tapped chips write [text]; once the user edits it, it is theirs and
 * the chips stop writing over it.
 */
data class TastePicks(
    /** Chosen chips' directory tags, in tap order. */
    val tags: List<String> = emptyList(),
    val text: String = "",
    /** The sentence the chips wrote; anything else in [text] was typed. */
    val built: String = "",
    /** Chips lit by the sentence, not by a tap. */
    val fromText: Set<String> = emptySet(),
    /** Chips the user switched off; words do not light them again. */
    val untapped: Set<String> = emptySet()
) {
    val labels: List<String> get() = tags.map(::tasteLabel)

    fun type(words: String): TastePicks = copy(text = words.take(TASTE_MAX_QUERY))

    fun toggle(tag: String): TastePicks {
        val on = tag !in tags
        val newTags = if (on) tags + tag else tags - tag
        val sentence = tasteSentence(newTags.map(::tasteLabel))
        return copy(
            tags = newTags,
            // Never write over the user's own words.
            text = if (text.trim() == built) sentence else text,
            built = sentence,
            fromText = fromText - tag,
            untapped = if (on) untapped - tag else untapped + tag
        )
    }

    /**
     * A genre written rather than tapped counts too: its chip lights up, so the user sees it and
     * can take it off again. A chip the words lit goes out when the words no longer say it.
     */
    fun lightTyped(): TastePicks {
        val words = text
        var picks = this
        for (chip in TASTE_CHIPS) {
            val said = tasteMentions(words.trim(), chip.label)
            if (said && chip.tag !in picks.tags && chip.tag !in picks.untapped) {
                picks = picks.toggle(chip.tag)
                picks = picks.copy(fromText = picks.fromText + chip.tag)
            } else if (!said && chip.tag in picks.fromText) {
                picks = picks.toggle(chip.tag)
                picks = picks.copy(untapped = picks.untapped - chip.tag) // not the user's doing
            }
        }
        // Toggling must never rewrite their sentence.
        return picks.copy(text = words)
    }
}

private fun tasteLabel(tag: String): String = TASTE_CHIPS.first { it.tag == tag }.label

fun tasteSentence(labels: List<String>): String {
    if (labels.isEmpty()) return ""
    val last = labels.last()
    val list = if (labels.size == 1) last else labels.dropLast(1).joinToString(", ") + " and " + last
    return "I want to listen to $list"
}

// Android's regex engine is ICU, not the JVM's: the hyphens inside [...] stay escaped, and only
// IGNORE_CASE is used.
private val COUNTRY_AS_PLACE = Regex(
    """\b(my|the|this|that|our|your|their|any|every|which|what|home|a) (own )?country\b(?![\- ]music)""",
    RegexOption.IGNORE_CASE
)

/**
 * Whether the sentence names this chip's genre: "hip hop" and "hiphop" are Hip-hop, "chill out" is
 * Chill, and "my country" is a place, not the music.
 */
fun tasteMentions(text: String, label: String): Boolean {
    val said = COUNTRY_AS_PLACE.replace(text, " ")
    val word = label.replace("-", """[\- ]?""") + if (label == "Chill") """([\- ]?out)?""" else ""
    return Regex("""(^|[^\p{L}\p{N}\-])($word)($|[^\p{L}\p{N}\-])""", RegexOption.IGNORE_CASE)
        .containsMatchIn(said)
}

/** A chip tapped after the user typed is lit but not in their sentence. */
fun tasteQuery(typed: String, labels: List<String>): String {
    val missing = labels.filterNot { tasteMentions(typed, it) }
    return if (missing.isEmpty()) typed
    else "$typed. Also: ${missing.joinToString(", ")}".take(TASTE_MAX_QUERY)
}

/** The directory search behind one chip. */
fun tasteSearchParams(tag: String): Map<String, String> = mapOf(
    "tagList" to tag,
    "order" to "votes",
    "reverse" to "true",
    "hidebroken" to "true",
    "limit" to TASTE_PER_TAG.toString()
)

/** The address a station is saved and played under; also what tells two rows apart. */
val RadioBrowserStation.streamUrl: String get() = urlResolved.ifBlank { url }

private fun RadioBrowserStation.isIn(libraryUrls: Set<String>): Boolean =
    listOf(urlResolved, url).any { it.isNotBlank() && it in libraryUrls }

/** What Ask AI picked, less what the user already has. */
fun tasteAiMatches(picks: List<RadioBrowserStation>, libraryUrls: Set<String>): List<RadioBrowserStation> =
    picks.filter { it.streamUrl.isNotBlank() && !it.isIn(libraryUrls) }.distinctBy { it.streamUrl }

/**
 * One list per chosen chip, most-voted first ([found] is in the order of the chips). A station goes
 * under the first chip that finds it; [have] are already on offer under another name.
 */
fun tasteCatalogueLists(
    found: List<List<RadioBrowserStation>>,
    have: List<RadioBrowserStation>,
    libraryUrls: Set<String>
): List<List<RadioBrowserStation>> {
    val seen = have.mapTo(mutableSetOf()) { it.streamUrl }
    return found.map { list ->
        val fresh = mutableListOf<RadioBrowserStation>()
        for (station in list) {
            if (fresh.size == TASTE_PER_GENRE) break
            val url = station.streamUrl
            if (url.isBlank() || url in seen || station.isIn(libraryUrls)) continue
            seen += url
            fresh += station
        }
        fresh
    }
}

/** What matched the typed words keeps a group of its own; each chip's group is its genre's best. */
fun tasteGroups(
    labels: List<String>,
    lists: List<List<RadioBrowserStation>>,
    matched: List<RadioBrowserStation>?
): List<TasteGroup> {
    val byChip = labels.mapIndexed { i, label -> TasteGroup(label, lists.getOrNull(i).orEmpty()) }
    val shown = if (matched != null) listOf(TasteGroup(TASTE_PLAYLIST, matched)) + byChip else byChip
    return shown.filter { it.stations.isNotEmpty() }
}

/**
 * The create request for a picked station. `autoAdded` tells the server's guest cleanup that the
 * user did not add it by hand; no other request sends it.
 */
fun tasteStationRequest(station: RadioBrowserStation, playlistId: String?) = CreateStationRequest(
    name = station.name,
    url = station.streamUrl,
    playlistId = playlistId,
    iconUrl = station.favicon.ifBlank { null },
    codec = station.codec.trim().ifEmpty { null },
    bitrate = station.bitrate.takeIf { it > 0 },
    lossless = station.isLossless(),
    autoAdded = true
)
