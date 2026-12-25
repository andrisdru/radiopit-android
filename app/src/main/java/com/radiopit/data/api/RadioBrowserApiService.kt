package com.radiopit.data.api

import com.radiopit.data.model.RadioBrowserCategory
import com.radiopit.data.model.RadioBrowserStation
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.QueryMap

interface RadioBrowserApiService {

    @GET("json/stations/search")
    suspend fun searchStations(@QueryMap params: Map<String, String>): Response<List<RadioBrowserStation>>

    // Votes, not clicks: clickcount is a 24-hour tally one client can inflate
    // overnight, and in October 2026 it ranked sixteen Nigerian stations above
    // BBC World Service. Same choice as the web player's Top Stations button.
    @GET("json/stations/topvote/50?hidebroken=true")
    suspend fun getTopStations(): Response<List<RadioBrowserStation>>

    @GET("json/tags?order=stationcount&reverse=true&hidebroken=true&limit=100")
    suspend fun getTags(): Response<List<RadioBrowserCategory>>

    @GET("json/countries?order=stationcount&reverse=true&limit=100")
    suspend fun getCountries(): Response<List<RadioBrowserCategory>>

    /** Every country, with its ISO code: the Search tab's country list (about 220 entries). */
    @GET("json/countries")
    suspend fun getCountryList(@QueryMap params: Map<String, String>): Response<List<RadioBrowserCategory>>

    /**
     * Directory entries whose stream URL is exactly [url] (url_resolved or url) — radio-browser's
     * own /json/stations/byurl. A saved station keeps only its URL, not the stationuuid, so this
     * is how the library's "Station info" finds it. On our mirror since 2026-12-01.
     */
    @GET("json/stations/byurl")
    suspend fun stationsByUrl(
        @Query("url") url: String,
        @Query("limit") limit: Int = 10
    ): Response<List<RadioBrowserStation>>

    @GET("json/languages?order=stationcount&reverse=true&hidebroken=true&limit=100")
    suspend fun getLanguages(): Response<List<RadioBrowserCategory>>

    /**
     * Categories whose name contains [filter] — radio-browser's own
     * /json/tags/<filter> form, which our mirror serves too. How Browse reaches
     * past the top 100 that the unfiltered calls above return. [category] is
     * "tags", "countries" or "languages"; @Path encodes [filter], so a "/" or
     * "&" in it stays part of the term.
     */
    @GET("json/{category}/{filter}")
    suspend fun getCategoriesFiltered(
        @Path("category") category: String,
        @Path("filter") filter: String,
        @QueryMap params: Map<String, String>
    ): Response<List<RadioBrowserCategory>>
}
