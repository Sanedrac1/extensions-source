import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Manhua Zonghe"
    versionCode = 1
    contentWarning = ContentWarning.NSFW // or MIXED, please confirm
    theme = "madara"

    source {
        lang = "en"
        baseUrl = "https://www.manhuazonghe.com"
    }
}
