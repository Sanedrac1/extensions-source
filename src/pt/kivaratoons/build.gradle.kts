import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "KivaraToons"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        lang = "pt-BR"
        baseUrl = "https://kivaratoons.com"
    }

    deeplink {
        host("kivaratoons.com")
        path("/obra/..*")
        path("/manhwa/..*")
        path("/reader/..*")
    }
}
