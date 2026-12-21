// use an integer for version numbers
version = 1

cloudstream {
    language = "en"
    description = "Movies and TV shows from Reezn (reezntvapp.com) - TMDB catalogue with multiple stream servers (VidRock, VidLink and embeds), subtitles and a Cloudflare bypass"
    authors = listOf("khalsatorrent-droid")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://www.google.com/s2/favicons?domain=reezntvapp.com&sz=128"
}
