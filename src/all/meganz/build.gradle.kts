import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MEGA"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "Mega"
    versionCode = 24
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "all"
        baseUrl = "https://mega.nz"
    }
}

dependencies {
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:filenameutils"))
}
