import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Wing Zero Plus"
    versionCode = 18
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://plus.wing-zero-network.org"
    }
}

dependencies {
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:filenameutils"))
}
