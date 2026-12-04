import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Wing Zero Plus"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "WingZeroPlus"
    versionCode = 16
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "es"
        baseUrl = "https://plus.wing-zero-network.org"
    }
}

dependencies {
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:filenameutils"))
}
