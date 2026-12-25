import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Twatt"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "fr"
        baseUrl = "https://twatt.fr"
    }
}

dependencies {

    implementation(project(":lib:dataimage"))
}
