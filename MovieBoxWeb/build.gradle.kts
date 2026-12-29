// use an integer for version numbers
version = 2

cloudstream {
    language = "en"
    description = "Movies, TV shows, anime and short dramas from MovieBox (moviebox.ac) - direct 360p to 1080p streams with subtitles. Blocked by some internet providers, which then needs a VPN"
    authors = listOf("khalsatorrent-droid")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "Anime", "AsianDrama")
    iconUrl = "https://www.google.com/s2/favicons?domain=moviebox.ac&sz=128"
}
