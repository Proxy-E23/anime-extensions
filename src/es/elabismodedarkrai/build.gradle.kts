import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "El Abismo de Darkrai"
    versionCode = 11
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://sites.google.com/view/elabismodedarkrai"
    }
}

dependencies {
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:filenameutils"))
}
