import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Google Drive"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "GoogleDrive"
    versionCode = 35
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "all"
        id = 4222017068256633289L
        baseUrl = "https://drive.google.com"
    }
}

dependencies {
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:googledrivescraper"))
    implementation(project(":lib:filenameutils"))
}
