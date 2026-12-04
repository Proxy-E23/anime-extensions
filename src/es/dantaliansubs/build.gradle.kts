import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DantalianSubs"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "DantalianSubs"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "es"
        baseUrl = "https://dantaliansubs.moe"
    }
}

dependencies {
    implementation(project(":lib:googledrivescraper"))
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:cloudflareinterceptor"))
}
