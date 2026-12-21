// use an integer for version numbers
version = 1

cloudstream {
    language = "en"
    description = "Movies and TV shows from MegaBox HD - the original app's catalogue API (main, detail, stream and search) with AES responses, a configurable server address, Cloudflare bypass and a debug log"
    authors = listOf("khalsatorrent-droid")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     */
    status = 3

    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://www.google.com/s2/favicons?domain=megaboxhd.com&sz=128"
}
