import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nyaa (Torrent)"
    versionCode = 20
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://nyaa.si"
    }
    source {
        name = "Nyaa Sukebein (Torrent)"
        lang = "all"
        baseUrl = "https://sukebei.nyaa.si"
    }

    deeplink {
        host("nyaa.si")
        path("/view/..*")
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
}
