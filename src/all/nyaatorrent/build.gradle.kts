import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nyaa (Torrent)"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "NyaaFactory"
    versionCode = 19
    contentWarning = ContentWarning.MIXED
    libVersion = "14"
    // Sin torrent = true: con esa marca la app inicia el servidor torrent al abrir un anime y no al reproducir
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
