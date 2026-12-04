import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Kite Subs"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "KiteSubs"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://kitesubs.ktrow.net"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:mediafireextractor"))
    implementation(project(":lib:megaextractor"))
}
