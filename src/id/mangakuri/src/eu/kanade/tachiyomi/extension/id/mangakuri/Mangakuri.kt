package eu.kanade.tachiyomi.extension.id.mangakuri

import eu.kanade.tachiyomi.multisrc.loneseal.ChapterPagesResponseDto
import eu.kanade.tachiyomi.multisrc.loneseal.LoneSeal
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.utils.getLocalStorage
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Source
abstract class Mangakuri : LoneSeal() {
    override val overloadedGenres = super.overloadedGenres + setOf("yaoi")

    private var bearerToken: String? = null

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val parts = chapter.url.trim('/').split("/chapter/")
        val seriesSlug = parts[0].substringAfterLast('/')
        val chapterSlug = parts[1]

        bearerToken = bearerToken ?: getLocalStorage(baseUrl, "token")
        val reqHeaders = headersBuilder().apply {
            bearerToken?.let { set("Authorization", "Bearer $it") }
        }.build()

        val raw = client.get("$apiUrl/series/comic/$seriesSlug/chapter/$chapterSlug", reqHeaders, Fetch.XHR)
            .parseAs<JsonElement>()
        val dto = raw.parseAs<ChapterPagesResponseDto>()
        if (dto.chapter.pages.isEmpty()) {
            val access = raw.parseAs<MangakuriChapterAccessDto>().chapter
            if (access.passwordRequired) error("Password required")
            if (access.loginRequired == true) {
                bearerToken = null
                error("Login in WebView and retry")
            }
        }
        return toPageList(dto)
    }

    @Serializable
    private class MangakuriChapterAccessDto(
        val chapter: ChapterAccess,
    )

    @Serializable
    private class ChapterAccess(
        val passwordRequired: Boolean = false,
        val loginRequired: Boolean? = null,
    )
}
