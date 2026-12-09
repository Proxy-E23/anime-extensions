import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DantalianSubs"
    versionCode = 13
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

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
