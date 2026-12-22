// use an integer for version numbers
version = 4

cloudstream {
    language = "en"
    description = "Movies and TV shows from Flixoid (FlixTech) - TMDB catalogue with multiple stream servers (VidRock, VidLink, VidFast, Vidsrc and more), subtitles and a Cloudflare bypass"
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
    iconUrl = "https://www.google.com/s2/favicons?domain=flixoid.com&sz=128"
}
