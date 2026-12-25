import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Wing Zero Network"
    versionCode = 21
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://wing-zero-network.org/v2"
    }
}

dependencies {
    implementation(project(":lib:mp4fixproxy"))
}
