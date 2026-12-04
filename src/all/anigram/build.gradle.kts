import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniGram"
    // Clase escrita a mano: los bloques source { } solo describen las fuentes (metadatos) y no generan código
    className = "AniGram"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "all"
        baseUrl = "https://telegram.org"
    }
}

android {
    buildTypes {
        release {
            // TDLib llama a sus clases por nombre desde código nativo: no se minimiza esta extensión
            isMinifyEnabled = false
        }
    }
    defaultConfig {
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    packaging {
        jniLibs {
            // Obliga a extraer libtdjni.so al disco: se carga a mano con System.load
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":lib:filenameutils"))
    //noinspection UseTomlInstead
    implementation("com.github.tdlibx:td:1.8.56")
    //noinspection UseTomlInstead
    implementation("com.github.komikku-app.nanohttpd:nanohttpd:4ccb73a3c3334fbbca8a5ffac557aec609f87387")
}
