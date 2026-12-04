plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:playlistutils"))
}

yuzono {
    baseVersionCode = 12
    libVersion = "16"
}
