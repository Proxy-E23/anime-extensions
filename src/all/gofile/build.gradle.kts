import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Gofile"
    versionCode = 15
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://gofile.io"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:gofileextractor"))
    implementation(project(":lib:covers"))
    implementation(project(":lib:malclient"))
}
