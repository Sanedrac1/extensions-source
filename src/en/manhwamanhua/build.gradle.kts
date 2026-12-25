import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "ManhwaManhua"
    versionCode = 0
    contentWarning = ContentWarning.NSFW // or MIXED, please confirm
    theme = "madara"

    source {
        lang = "en"
        baseUrl = "https://manhwamanhua.com"
    }
}
