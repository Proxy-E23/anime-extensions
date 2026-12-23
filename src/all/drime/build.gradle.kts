import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Drime"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://app.drime.cloud"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:drimeextractor"))
    implementation(project(":lib:malclient"))
    implementation(project(":lib:covers"))
}
