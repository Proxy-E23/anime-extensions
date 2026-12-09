import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MEGA"
    versionCode = 28
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://mega.nz"
    }
}

dependencies {
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:filenameutils"))
}
