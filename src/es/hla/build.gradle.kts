import io.github.keiyoushi.gradle.api.ContentWarning
import java.util.Base64

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "H-La"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://" + String(
            Base64.getDecoder().decode("aGVudGFpbGEuY29t"),
            Charsets.UTF_8,
        )
    }
}

dependencies {
    implementation(project(":lib:mediafireextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:megaextractor"))
    implementation(project(":lib:voeextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:universalextractor"))
}
