dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

// use an integer for version numbers
version = 11

cloudstream {
    language = "en"
    description = "Search music in several catalogues (JioSaavn, Deezer, Apple Music, SoundCloud, YouTube Music), then let your own Telegram bots download it. Sign in to Telegram once, add any number of bots, pick the catalogue and the bot, and the file the bot sends back is played."
    authors = listOf("khalsatorrent-droid")

    status = 1
    tvTypes = listOf("Music", "Others")
    iconUrl = "https://www.google.com/s2/favicons?domain=telegram.org&sz=128"
}

// The CloudStream build only packs the Kotlin compiler's output into the plugin. The Telegram login
// code under src/main/java is compiled by javac, so without this its classes are missing from the
// plugin and anything that touches them fails with "Class not found".
afterEvaluate {
    tasks.matching { it.name == "compileDex" }.configureEach {
        val javac = tasks.named("compileDebugJavaWithJavac", org.gradle.api.tasks.compile.JavaCompile::class.java)
        dependsOn(javac)
        val input = javaClass.getMethod("getInput").invoke(this) as org.gradle.api.file.ConfigurableFileCollection
        input.from(javac.flatMap { it.destinationDirectory })
    }
}
