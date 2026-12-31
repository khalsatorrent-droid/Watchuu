package com.watchuu.apexmovies

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Document

/** ApexMovies (apexmovies.net), a WordPress site. Its pages give the TMDB id; the details come from TMDB. */
class ApexMoviesProvider : MainAPI() {
    override var mainUrl = "https://apexmovies.net"
    override var name = "ApexMovies"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // where TMDB itself is blocked
    private val spareTmdb = "https://redflix.one/api/tmdb"
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbApiKey = "4e44d9029b1270a757cddc766a1bcb63"
    private val tmdbImg = "https://image.tmdb.org/t/p/w500"
    private val tmdbBack = "https://image.tmdb.org/t/p/original"

    private val ua =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    // ---------------------------------------------------------------- home page

    override val mainPage = mainPageOf(
        "movies" to "Latest Movies",
        "tv-series" to "Latest TV Series",
        "action" to "Action",
        "adventure" to "Adventure",
        "animation" to "Animation",
        "comedy" to "Comedy",
        "crime" to "Crime",
        "documentary" to "Documentary",
        "drama" to "Drama",
        "family" to "Family",
        "fantasy" to "Fantasy",
        "horror" to "Horror",
        "mystery" to "Mystery",
        "romance" to "Romance",
        "science-fiction" to "Science Fiction",
        "thriller" to "Thriller",
        "war" to "War",
    )

    // ---------------------------------------------------------------- TMDB models

    data class TmdbGenre(val id: Int? = null, val name: String? = null)

    data class TmdbSeason(
        @JsonProperty("season_number") val seasonNumber: Int = 0,
        @JsonProperty("episode_count") val episodeCount: Int? = null,
    )

    data class TmdbVideo(val key: String? = null, val site: String? = null, val type: String? = null)
    data class TmdbVideos(val results: List<TmdbVideo>? = null)
    data class TmdbCast(val name: String? = null, val character: String? = null, @JsonProperty("profile_path") val profilePath: String? = null)
    data class TmdbCredits(val cast: List<TmdbCast>? = null)

    data class TmdbDetail(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        val overview: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        val runtime: Int? = null,
        @JsonProperty("vote_average") val voteAverage: Double? = null,
        val genres: List<TmdbGenre>? = null,
        val status: String? = null,
        @JsonProperty("original_language") val originalLanguage: String? = null,
        val seasons: List<TmdbSeason>? = null,
        val videos: TmdbVideos? = null,
        val credits: TmdbCredits? = null,
    )

    data class TmdbEpisode(
        @JsonProperty("episode_number") val episodeNumber: Int = 0,
        @JsonProperty("season_number") val seasonNumber: Int = 0,
        val name: String? = null,
        val overview: String? = null,
        @JsonProperty("still_path") val stillPath: String? = null,
        val runtime: Int? = null,
        @JsonProperty("air_date") val airDate: String? = null,
    )

    data class TmdbSeasonDetail(val episodes: List<TmdbEpisode>? = null)

    @Volatile
    private var spareFirst = false

    /** TMDB, or the spare address when it can't be reached. The one that answered is asked first next time. */
    private suspend fun tmdbGet(path: String): String {
        val sep = if (path.contains("?")) "&" else "?"
        var error: Exception? = null
        for (spare in listOf(spareFirst, !spareFirst)) {
            try {
                val r = app.get(
                    if (spare) "$spareTmdb$path${sep}api_key=&language=en-US"
                    else "$tmdbApi$path${sep}api_key=$tmdbApiKey&language=en-US",
                    headers = mapOf("Accept" to "application/json", "User-Agent" to ua) +
                        (if (spare) mapOf("Referer" to "https://redflix.one/") else emptyMap()),
                    timeout = 12L
                )
                val t = r.text
                if (r.code in 200..299 && t.trimStart().startsWith("{")) {
                    spareFirst = spare
                    return t
                }
                error = ErrorLoadingException("TMDB answered ${r.code}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e
            }
        }
        throw error ?: ErrorLoadingException("TMDB did not answer")
    }

    // ------------------------------------------------------------ list / search

    private suspend fun document(url: String): Document {
        val r = app.get(url, headers = mapOf("User-Agent" to ua), timeout = 25L)
        if (r.code !in 200..299) throw ErrorLoadingException("$url answered ${r.code}")
        return r.document
    }

    private fun Document.cards(): List<SearchResponse> = select("div.item[id^=post-]").mapNotNull { card ->
        val link = card.selectFirst("div.meta a[href]") ?: return@mapNotNull null
        val title = link.text().ifBlank { return@mapNotNull null }
        val poster = card.selectFirst("div.poster img")?.attr("src")?.takeIf { it.startsWith("http") }
        val year = card.selectFirst(".poster-year")?.text()?.toIntOrNull()
        val score = card.selectFirst(".poster-rating")?.text()?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }
            ?.let { Score.from10(it.toString()) }
        if (card.selectFirst("div.meta .type")?.text().equals("Movie", true)) {
            newMovieSearchResponse(title, link.attr("href"), TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        } else {
            newTvSeriesSearchResponse(title, link.attr("href"), TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        }
    }.distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = document("$mainUrl/category/${request.data}/" + if (page > 1) "page/$page/" else "")
        return newHomePageResponse(request.name, doc.cards(), doc.selectFirst("a.page-link.next") != null)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return document("$mainUrl/?s=" + URLEncoder.encode(query.trim(), "UTF-8")).cards()
    }

    // Playback: play|id|season|episode|year|Title
    private fun payloadParts(raw: String): List<String> = raw.trim().removePrefix("$mainUrl/").split("|")

    // --------------------------------------------------------------------- load

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? =
        loadRaw(url)?.let { com.watchuu.common.WatchuuMeta.enrich(it) }

    private suspend fun loadRaw(url: String): LoadResponse? {
        val doc = document(url)
        val html = doc.html()
        val showId = Regex("var Episodes\\s*=\\s*\\{[^}]*?\"tvid\":\"(\\d+)\"").find(html)?.groupValues?.get(1)
        val tmdbType = if (showId != null) "tv" else "movie"
        val tmdbId = showId ?: Regex("var Servers\\s*=\\s*\\{[^}]*?\"id\":\"(\\d+)\"").find(html)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("This page has no video")
        val fallbackTitle = doc.title()

        val detail = try {
            parseJson<TmdbDetail>(tmdbGet("/$tmdbType/$tmdbId?append_to_response=credits,videos"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        val title = detail.title ?: detail.name ?: fallbackTitle
        val year = (detail.releaseDate ?: detail.firstAirDate)?.take(4)?.toIntOrNull()
        val poster = detail.posterPath?.let { tmdbImg + it }
        val bg = detail.backdropPath?.let { tmdbBack + it }
        val genres = detail.genres?.mapNotNull { it.name } ?: emptyList()
        val score = detail.voteAverage?.takeIf { it > 0 }?.let { Score.from10(it.toString()) }
        val trailer = detail.videos?.results
            ?.firstOrNull { it.site == "YouTube" && it.type == "Trailer" && it.key != null }
            ?.key?.let { "https://www.youtube.com/watch?v=$it" }
        val actors = detail.credits?.cast?.take(15)?.mapNotNull { c ->
            val n = c.name ?: return@mapNotNull null
            ActorData(Actor(n, c.profilePath?.let { tmdbImg + it }), roleString = c.character)
        }
        val recs = doc.cards().filter { it.url != url }

        if (tmdbType == "movie") {
            val data = "$mainUrl/play|$tmdbId|||${year ?: ""}|$title"
            return newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bg
                this.year = year
                this.plot = detail.overview
                this.tags = genres
                this.score = score
                this.duration = detail.runtime
                this.actors = actors
                this.recommendations = recs
                addTrailer(trailer)
            }
        }

        val episodes = coroutineScope {
            detail.seasons
                ?.filter { it.seasonNumber > 0 && (it.episodeCount ?: 0) > 0 }
                ?.map { season ->
                    async {
                        try {
                            parseJson<TmdbSeasonDetail>(tmdbGet("/tv/$tmdbId/season/${season.seasonNumber}"))
                                .episodes ?: emptyList()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // season details failed: still list numbered episodes
                            (1..(season.episodeCount ?: 0)).map {
                                TmdbEpisode(episodeNumber = it, seasonNumber = season.seasonNumber)
                            }
                        }
                    }
                }?.awaitAll()?.flatten() ?: emptyList()
        }.map { ep ->
            newEpisode("$mainUrl/play|$tmdbId|${ep.seasonNumber}|${ep.episodeNumber}|${year ?: ""}|$title") {
                this.name = ep.name
                this.season = ep.seasonNumber
                this.episode = ep.episodeNumber
                this.posterUrl = ep.stillPath?.let { tmdbImg + it }
                this.description = ep.overview
                this.runTime = ep.runtime
                addDate(ep.airDate)
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.year = year
            this.plot = detail.overview
            this.tags = genres
            this.score = score
            this.actors = actors
            this.recommendations = recs
            this.showStatus = when (detail.status) {
                "Returning Series" -> ShowStatus.Ongoing
                "Ended", "Canceled" -> ShowStatus.Completed
                else -> null
            }
            addTrailer(trailer)
        }
    }

    // -------------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean =
        com.watchuu.common.WatchuuLinks.process(data, subtitleCallback, callback) { __cb ->
            loadLinksRaw(data, isCasting, subtitleCallback, __cb)
        }

    private suspend fun loadLinksRaw(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val p = payloadParts(data)
        if (p.size < 6 || p[0] != "play") return false
        val target = Target(p[1], p[2].toIntOrNull(), p[3].toIntOrNull())
        return EmbedSources(name, "CineWave", null, subtitleCallback, callback).run(target)
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor? = VidSrc.interceptor(extractorLink)
}
