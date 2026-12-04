plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:dopeflixextractor"))
}

yuzono {
    baseVersionCode = 29
    libVersion = "14"
}
