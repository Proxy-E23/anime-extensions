import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MediaFire"
    versionCode = 43
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://www.mediafire.com"
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    implementation(project(":lib:mediafireextractor"))
    implementation(project(":lib:covers"))
    implementation(project(":lib:malclient"))
    implementation(project(":lib:webviewanimeeditor"))
}
