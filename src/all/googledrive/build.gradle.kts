import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Google Drive"
    versionCode = 43
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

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
    implementation(project(":lib:malclient"))
    implementation(project(":lib:covers"))
    implementation(project(":lib:mp4fixproxy"))
}
