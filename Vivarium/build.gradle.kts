version = 10

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

cloudstream {
    language = "en"
    description = "Movies and TV from Vivarium (vivarium.st) - TMDB catalog, streams read from the site's own player in a hidden browser"
    authors = listOf("khalsatorrent-droid")

    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://www.google.com/s2/favicons?domain=vivarium.st&sz=128"
}
