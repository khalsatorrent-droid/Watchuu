// use an integer for version numbers
version = 3

cloudstream {
    language = "en"
    description = "Movies and TV series from M4uHD (m4uhd.vip) - HD streams from the site's own player"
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
    iconUrl = "https://www.google.com/s2/favicons?domain=m4uhd.vip&sz=128"
}
