import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MediaFire"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "MediaFireSrc"
    versionCode = 15
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "all"
        baseUrl = "https://www.mediafire.com"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:mediafireextractor"))
}
