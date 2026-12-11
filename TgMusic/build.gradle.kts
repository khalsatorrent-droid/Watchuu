dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

// use an integer for version numbers
version = 3

cloudstream {
    language = "en"
    description = "Search music in several catalogues (JioSaavn, Deezer, Apple Music, SoundCloud, YouTube Music), then let your own Telegram bots download it. Sign in to Telegram once, add any number of bots, pick the catalogue and the bot, and the file the bot sends back is played."
    authors = listOf("khalsatorrent-droid")

    status = 1
    tvTypes = listOf("Music", "Others")
    iconUrl = "https://www.google.com/s2/favicons?domain=telegram.org&sz=128"
}
