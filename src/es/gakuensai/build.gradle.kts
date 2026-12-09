import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Gakuensai Fansub"
    versionCode = 10
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.gakuensai.xyz"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:mediafireextractor"))
}
