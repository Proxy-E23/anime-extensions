import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Drime"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "DrimeSrc"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "all"
        baseUrl = "https://app.drime.cloud"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:drimeextractor"))
}
