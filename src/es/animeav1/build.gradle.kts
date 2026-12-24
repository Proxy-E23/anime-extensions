import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeAv1"
    versionCode = 17
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://animeav1.com"
    }
}

dependencies {
    implementation(project(":lib:hlsdash"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:megaextractor"))
}
