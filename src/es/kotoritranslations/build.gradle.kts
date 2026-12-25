import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Kotori Translations"
    versionCode = 3
    contentWarning = ContentWarning.NSFW

    source {
        baseUrl = "https://kotoritranslations.online"
        lang = "es"
    }

    deeplink {
        host("kotoritranslations.online")
        path("/serie/..*")
        path("/lector/..*")
    }
}
