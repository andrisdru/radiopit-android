package com.radiopit.data.util

import android.net.Uri
import com.radiopit.data.model.RadioBrowserCategory
import java.util.Locale

// The Add Station search's filters, kept in step with the web player's (`rbFormParams()` and
// `rbSafeHomepage()` in web/public/app.js). Every parameter is one the `/json` directory mirror
// understands (backend/src/directory/query.js).

/** The Quality filter: a minimum bitrate, or the directory's derived `lossless` tag. */
enum class SearchQuality(val label: String, val params: Map<String, String>) {
    ANY("Any", emptyMap()),
    K128("128k+", mapOf("bitrateMin" to "128")),
    K192("192k+", mapOf("bitrateMin" to "192")),
    K320("320k+", mapOf("bitrateMin" to "320")),
    // tagList, not tag, so it combines with a genre the user typed.
    LOSSLESS("Lossless", mapOf("tagList" to "lossless"))
}

/** A country the search can filter on: [code] is what goes out (`countrycode`), [name] what is shown. */
data class CountryOption(val code: String, val name: String, val stationCount: Int)

/**
 * The directory's country list, in the order it came (most stations first), with readable names.
 * The directory spells names out in full ("The United Kingdom Of Great Britain And Northern
 * Ireland"), so the name comes from the code instead, falling back to the directory's.
 */
fun countryOptions(raw: List<RadioBrowserCategory>): List<CountryOption> =
    raw.filter { it.isoCode.length == 2 && it.stationCount > 0 }
        .map {
            val code = it.isoCode.uppercase(Locale.ROOT)
            val shown = Locale("", code).getDisplayCountry(Locale.ENGLISH)
            CountryOption(code, if (shown.isNotBlank() && shown != code) shown else it.name, it.stationCount)
        }

// What people type that is neither the ISO code nor the English name. A substring search on the
// directory's names is what this replaces: "uk" found Ukraine and "usa" found nothing.
private val COUNTRY_ALIASES = mapOf(
    "uk" to "GB", "britain" to "GB", "great britain" to "GB", "england" to "GB",
    "usa" to "US", "america" to "US", "united states of america" to "US"
)

/**
 * The country typed text means, or null when it is unclear: an alias, an exact code or name, or
 * else the one name that contains it. Null lets the caller fall back to the old substring search
 * rather than guess.
 */
fun resolveCountry(text: String, options: List<CountryOption>): CountryOption? {
    val t = text.trim().lowercase(Locale.ROOT)
    if (t.isEmpty()) return null
    COUNTRY_ALIASES[t]?.let { code -> return options.firstOrNull { it.code == code } }
    options.firstOrNull { it.code.equals(t, ignoreCase = true) || it.name.equals(t, ignoreCase = true) }
        ?.let { return it }
    return options.filter { it.name.contains(t, ignoreCase = true) }.singleOrNull()
}

/** Suggestions for the country field: the busiest ten when empty, else what matches the text. */
fun countrySuggestions(text: String, options: List<CountryOption>, max: Int = 8): List<CountryOption> {
    val t = text.trim()
    if (t.isEmpty()) return options.take(10)
    val matches = options.filter { it.name.contains(t, ignoreCase = true) || it.code.equals(t, ignoreCase = true) }
    return (listOfNotNull(resolveCountry(t, options)) + matches).distinct().take(max)
}

/** The flag emoji for an ISO 3166-1 alpha-2 code, or "" for anything else. */
fun countryFlag(code: String): String {
    if (code.length != 2 || !code.all { it.isLetter() }) return ""
    return code.uppercase(Locale.ROOT).map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
}

private val SCHEME = Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE)
private val BARE_HOST = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+([/?#]|$)", RegexOption.IGNORE_CASE)

/**
 * A station's homepage as a link that is safe to open, or null for no link. The value is whatever
 * a radio-browser submitter typed: only http/https with a dotted host gets through, so
 * `javascript:`, `intent:`, `file:` and junk ("", "null", "http://") never become a tap target.
 * A bare "www.example.com" gets https:// in front. Same rule as the web player's.
 */
fun safeHomepage(raw: String?): String? {
    var s = raw?.trim().orEmpty()
    // A backslash is refused: Uri reads https://evil.example\@good.example as host
    // good.example while a browser treats the backslash as / and opens evil.example, so the
    // label would name a different site than the one the tap opens.
    if (s.isEmpty() || s.any { it.isWhitespace() || it == '\\' }) return null
    // Add https:// only when no scheme is named, so a "javascript:" keeps its scheme and is refused below.
    if (!SCHEME.containsMatchIn(s)) {
        if (!BARE_HOST.containsMatchIn(s)) return null
        s = "https://$s"
    }
    val uri = Uri.parse(s)
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host ?: return null
    if (!host.contains('.')) return null
    return s
}

/** "fip.fr" for "https://www.fip.fr/jazz": what the Website row shows. */
fun homepageLabel(url: String): String =
    Uri.parse(url).host?.removePrefix("www.") ?: url
