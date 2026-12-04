import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Collected Notes"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "CollectedNotesSrc"
    versionCode = 14
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "all"
        baseUrl = "https://collectednotes.com"
    }
}

dependencies {
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:googledrivescraper"))
    implementation(project(":lib:filenameutils"))
}
