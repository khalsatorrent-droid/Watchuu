// use an integer for version numbers
version = 2

cloudstream {
    language = "en"
    description = "Movies and TV shows from PrimeWire (primewire.mov) - community links to Voe, Dood, Vidmoly, Streamwish, Filemoon and more. If Cloudflare asks \"Verify you are human\", tick the box in the window once; the pass is then reused."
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
    iconUrl = "https://www.google.com/s2/favicons?domain=primewire.mov&sz=128"
}
