// use an integer for version numbers
version = 1

cloudstream {
    language = "en"
    description = "Movies and TV shows from subSL (subsl.top) - direct 720p/1080p streams with Sinhala subtitles"
    authors = listOf("khalsatorrent-droid")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "AsianDrama")
    iconUrl = "https://www.google.com/s2/favicons?domain=subsl.top&sz=128"
}
