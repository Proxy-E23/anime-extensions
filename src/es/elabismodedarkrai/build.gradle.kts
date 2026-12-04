import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "El Abismo de Darkrai"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "ElAbismoDeDarkrai"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "es"
        baseUrl = "https://sites.google.com/view/elabismodedarkrai"
    }
}

dependencies {
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:filenameutils"))
}
