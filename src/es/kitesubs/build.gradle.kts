import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Kite Subs"
    versionCode = 11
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
