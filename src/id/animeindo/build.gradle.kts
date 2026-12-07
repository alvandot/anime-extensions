import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeIndo"
    versionCode = 26
    contentWarning = ContentWarning.SAFE
    libVersion = "14"
    theme = "animestream"

    source {
        lang = "id"
        baseUrl = "https://anime-indo.lol"
    }
}

dependencies {
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:gdriveplayerextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:youruploadextractor"))
    implementation(project(":lib:okruextractor"))
}
