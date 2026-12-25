import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Lector Hentai"
    versionCode = 4
    contentWarning = ContentWarning.NSFW

    source {
        baseUrl = "https://lectorhentai.com"
        lang = "es"
    }

    deeplink {
        host("lectorhentai.com")
        path("/manga/..*")
        path("/read/..*")
    }
}
