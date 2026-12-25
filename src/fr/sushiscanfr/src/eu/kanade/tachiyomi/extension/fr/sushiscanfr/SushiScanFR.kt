package eu.kanade.tachiyomi.extension.fr.sushiscanfr

import eu.kanade.tachiyomi.multisrc.mangathemesia.MangaThemesia
import keiyoushi.annotation.Source
import keiyoushi.source.model.SManga
import org.jsoup.nodes.Document

@Source
abstract class SushiScanFR : MangaThemesia() {
    override val mangaUrlDirectory = "/catalogue"
    override val seriesAuthorSelector = ".imptdt:contains(Auteur) i, .fmed b:contains(Auteur)+span"
    override val seriesStatusSelector = ".imptdt:contains(Statut) i"
    override fun String?.parseStatus(): SManga.Status = when {
        this == null -> SManga.Status.UNKNOWN
        this.contains("En Cours", ignoreCase = true) -> SManga.Status.ONGOING
        this.contains("Terminé", ignoreCase = true) -> SManga.Status.COMPLETED
        else -> SManga.Status.UNKNOWN
    }

    override fun mangaDetailsParse(document: Document): SManga = super.mangaDetailsParse(document).apply {
        status = document.select(seriesStatusSelector).text().parseStatus()
    }
}
