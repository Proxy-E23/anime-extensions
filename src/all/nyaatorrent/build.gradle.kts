import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nyaa (Torrent)"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "NyaaFactory"
    versionCode = 17
    contentWarning = ContentWarning.MIXED
    libVersion = "14"
    torrent = true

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
