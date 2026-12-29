// use an integer for version numbers
version = 3

cloudstream {
    language = "en"
    description = "Movies and TV shows from PressPlayZ (pressplayz.top) - TMDB catalogue played through the VidNext server, with VidFast as backup"
    authors = listOf("khalsatorrent-droid")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://www.google.com/s2/favicons?domain=pressplayz.top&sz=128"
}
