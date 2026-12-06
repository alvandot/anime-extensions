import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Javtiful"
    versionCode = 4
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://javtiful.com"
    }

    source {
        name = "Javtiful (Artists)"
        lang = "en"
        baseUrl = "https://javtiful.com"
    }
}
