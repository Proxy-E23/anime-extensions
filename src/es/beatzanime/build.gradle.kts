import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "BeatZ Anime"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "BeatZAnime"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "es"
        baseUrl = "https://www.beatz-anime.net"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
}
