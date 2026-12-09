import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "BeatZ Anime"
    versionCode = 12
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.beatz-anime.net"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
}
