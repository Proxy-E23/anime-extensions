import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "FallenSubs"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "FallenSubs"
    versionCode = 16
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "es"
        baseUrl = "https://www.fallensubs.com"
    }
}

dependencies {
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:filenameutils"))
}
