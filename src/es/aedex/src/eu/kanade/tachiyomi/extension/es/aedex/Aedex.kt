package eu.kanade.tachiyomi.extension.es.aedex

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.multisrc.catharsis.Catharsis
import eu.kanade.tachiyomi.multisrc.catharsis.ChapterDto
import eu.kanade.tachiyomi.multisrc.catharsis.MangaDto
import eu.kanade.tachiyomi.multisrc.catharsis.ReaderPassDto
import eu.kanade.tachiyomi.multisrc.catharsis.ReaderPassRequest
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Instant

@Source
abstract class Aedex :
    Catharsis(),
    ConfigurableSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    override val apiUrl get() = "$baseUrl/api/backend"

    override val apiHeaders get() = headersBuilder()
        .set("System", "aedex")
        .set("X-FK-Sistema", "1")
        .build()

    override val mangaPath = "comic"

    override fun mangaKey(manga: MangaDto) = manga.uuid?.takeIf { it.isNotBlank() } ?: manga.slug

    override suspend fun getPopularManga(page: Int): MangasPage {
        ensureAccessToken()
        return super.getPopularManga(page)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        ensureAccessToken()
        return super.getLatestUpdates(page)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        ensureAccessToken()
        return super.getSearchMangaList(page, query, filters)
    }

    override suspend fun fetchFilterData(): JsonElement {
        ensureAccessToken()
        return super.fetchFilterData()
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        ensureAccessToken()
        return super.getMangaByUrl(url)
    }

    // Must be a network interceptor so it runs AFTER OkHttp's BridgeInterceptor (which otherwise overwrites Cookie from CookieJar)
    override fun OkHttpClient.Builder.addReaderInterceptors(): OkHttpClient.Builder = addNetworkInterceptor(::sessionCookieInterceptor)
        .addInterceptor(::bearerInterceptor)
        .addInterceptor(ImageInterceptor(::renewSession))

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl/$mangaPath/${chapter.url}"

    // fecha_publicacion has no offset; the site shows date_created
    override fun chapterDate(chapter: ChapterDto) = Instant.tryParse(chapter.dateCreated)

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val html = client.get("$baseUrl/$mangaPath/${manga.url}", Fetch.DOCUMENT).body.string()
        val payload = extractNextPayload(html)
        val infoJson = extractInfoJson(payload)
            ?: throw IOException("No se encontró la información del manga en la página (${manga.url})")
        val info = infoJson.parseAs<MangaDto>()
        val key = mangaKey(info)
        val packedChapters = extractPackedChapters(payload)
            ?: throw IOException("No se encontró packedChapters en la página ($key)")
        val decodedChapters = decodePackedChapters(packedChapters, info.id.toString(), key)
            .parseAs<List<ChapterDto>>()
            .filter { it.estado == null || it.estado == "publicado" }
            .sortedWith(compareByDescending<ChapterDto> { it.temporada }.thenByDescending { it.numero })
            .map { it.toSChapter(key, info.scanlator, chapterDate(it)) }
        return SMangaUpdate(info.toSManga(key, baseUrl), decodedChapters)
    }

    private fun extractNextPayload(html: String): String {
        val marker = "self.__next_f.push([1,"
        val result = StringBuilder()
        var pos = 0
        while (true) {
            val idx = html.indexOf(marker, pos)
            if (idx == -1) break
            var i = idx + marker.length
            while (i < html.length && html[i].isWhitespace()) i++
            if (i >= html.length || html[i] != '"') {
                pos = i
                continue
            }
            val start = i
            i++
            var escaped = false
            while (i < html.length) {
                val ch = html[i]
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    result.append(html.substring(start, i + 1).parseAs<String>())
                    break
                }
                i++
            }
            pos = i + 1
        }
        return result.toString()
    }

    private fun extractInfoJson(payload: String): String? {
        val marker = "\"info\":{"
        val start = payload.indexOf(marker)
        if (start == -1) return null
        val objStart = start + marker.length - 1
        var depth = 0
        var inString = false
        var escaped = false
        for (i in objStart until payload.length) {
            val ch = payload[i]
            when {
                escaped -> escaped = false
                ch == '\\' && inString -> escaped = true
                ch == '"' -> inString = !inString
                !inString && ch == '{' -> depth++
                !inString && ch == '}' -> {
                    depth--
                    if (depth == 0) return payload.substring(objStart, i + 1)
                }
            }
        }
        return null
    }

    private fun extractPackedChapters(payload: String): String? {
        val value = PACKED_VALUE_REGEX.find(payload)?.groupValues?.get(1) ?: return null
        if (!value.startsWith("$")) return value
        val ref = value.removePrefix("$")
        val header = Regex("""(?:^|\n)${Regex.escape(ref)}:T([0-9a-f]+),""").find(payload) ?: return null
        val length = header.groupValues[1].toInt(16)
        val start = header.range.last + 1
        if (start + length > payload.length) return null
        return payload.substring(start, start + length)
    }

    private fun decodePackedChapters(packed: String, id: String, slug: String): String {
        val raw = Base64.decode(packed, Base64.DEFAULT)
        val seed = "$id~$slug"
        var state = FNV_OFFSET_BASIS
        for (ch in seed) {
            state = (state xor ch.code) * FNV_PRIME
        }
        if (state == 0) state = FALLBACK_SEED
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            val mask = (state ushr 8) and 0xFF
            out[i] = (raw[i].toInt() xor mask).toByte()
        }
        return out.decodeToString()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_SESSION_COOKIE
            title = "Cookie de sesión"
            summary = "Opcional si ya iniciaste sesión en WebView. Si está vacío, se usará la sesión del WebView automáticamente"
            dialogTitle = "Cookie de sesión (__Secure-next-auth.session-token)"
            setDefaultValue("")
        }.also(screen::addPreference)
    }

    private fun configuredSessionCookie(): String = preferences.getString(PREF_SESSION_COOKIE, "").orEmpty().trim()

    private fun webViewSessionCookie(): String = client.cookieJar
        .loadForRequest("$baseUrl/api/auth/session".toHttpUrl())
        .filter { it.name == DEFAULT_SESSION_COOKIE || it.name.startsWith("$DEFAULT_SESSION_COOKIE.") }
        .sortedBy { it.name }
        .joinToString(";") { "${it.name}=${it.value}" }

    private fun sessionCookieSnapshot(): Pair<String, Boolean>? {
        val manual = configuredSessionCookie()
        if (manual.isNotEmpty()) return "manual:$manual" to true
        val webView = webViewSessionCookie()
        if (webView.isNotEmpty()) return "webview:$webView" to false
        return null
    }

    private fun parseCookiePairs(raw: String): List<Pair<String, String>> {
        val cleaned = raw.removePrefix("Cookie:").removePrefix("cookie:").trim()
        if (cleaned.isEmpty()) return emptyList()
        return if ('=' in cleaned) {
            cleaned.split(';').mapNotNull { entry ->
                val idx = entry.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val name = entry.substring(0, idx).trim()
                val value = entry.substring(idx + 1).trim()
                if (name.isEmpty() || value.isEmpty()) return@mapNotNull null
                name to value
            }
        } else {
            listOf(DEFAULT_SESSION_COOKIE to cleaned)
        }
    }

    private fun sessionCookieInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val raw = configuredSessionCookie()
        if (raw.isEmpty() || request.url.host != baseUrl.toHttpUrl().host) {
            return chain.proceed(request)
        }
        val customPairs = parseCookiePairs(raw)
        if (customPairs.isEmpty()) return chain.proceed(request)
        val customNames = customPairs.map { it.first }.toSet()
        // Keep other cookies placed by BridgeInterceptor (such as ax_rp) while replacing any stale session cookie
        val existingCookies = request.header("Cookie").orEmpty()
            .split(';')
            .mapNotNull { entry ->
                val trimmed = entry.trim()
                val idx = trimmed.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val name = trimmed.substring(0, idx).trim()
                if (name in customNames) null else trimmed
            }
        val customCookies = customPairs.map { (name, value) -> "$name=$value" }
        val cookieHeader = (existingCookies + customCookies).joinToString("; ")
        return chain.proceed(
            request.newBuilder()
                .header("Cookie", cookieHeader)
                .build(),
        )
    }

    private val tokenLock = Mutex()

    @Volatile
    private var cachedAccessToken: String? = null

    @Volatile
    private var tokenCookieSnapshot: String? = null

    // The account's Bearer token goes only to the site's own host, never to CDNs or external readers
    private fun bearerInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = cachedAccessToken
        if (
            token.isNullOrEmpty() ||
            request.url.host != baseUrl.toHttpUrl().host ||
            request.header("Authorization") != null ||
            request.url.encodedPath.startsWith("/api/auth/")
        ) {
            return chain.proceed(request)
        }
        return chain.proceed(
            request.newBuilder()
                .header("Authorization", "Bearer $token")
                .build(),
        )
    }

    // Mints/refreshes the backend `access_token` from `/api/auth/session` using the configured cookie or WebView CookieJar
    private suspend fun ensureAccessToken(force: Boolean = false): Boolean {
        val (snapshot, isManual) = sessionCookieSnapshot() ?: run {
            cachedAccessToken = null
            tokenCookieSnapshot = null
            return false
        }
        return tokenLock.withLock {
            if (!force && !cachedAccessToken.isNullOrEmpty() && tokenCookieSnapshot == snapshot) {
                return@withLock true
            }
            val fresh = runCatching {
                client.get("$baseUrl/api/auth/session", headers, Fetch.XHR, CacheControl.FORCE_NETWORK)
                    .parseAs<AedexSessionDto>()
                    .token()
            }.getOrNull()
            if (fresh.isNullOrEmpty()) {
                cachedAccessToken = null
                tokenCookieSnapshot = null
                val message = if (isManual) {
                    "La Cookie de sesión de Aedex caducó o no es válida. Actualízala en los ajustes de Aedex o borra el campo para usar WebView"
                } else {
                    "La sesión de Aedex en WebView caducó. Vuelve a iniciar sesión en WebView"
                }
                throw IOException(message)
            }
            val changed = fresh != cachedAccessToken
            cachedAccessToken = fresh
            tokenCookieSnapshot = snapshot
            changed || !force
        }
    }

    // Signs the site's reader calls; its keys come with the chapter page
    @Volatile
    private var signer: ReaderSigner? = null

    // The reader pass is the site's `ax_rp` cookie, bound to the connection's IP
    override fun storedReaderPass(): ReaderPassDto? = client.cookieJar.loadForRequest("$baseUrl/lector/".toHttpUrl())
        .firstOrNull { it.name == PASS_COOKIE }
        ?.let { ReaderPassDto(it.value, it.expiresAt) }

    override suspend fun redeemReaderPass(capToken: String, sitekey: String, fetch: Fetch): ReaderPassDto {
        val signer = signer ?: throw IOException("Reader keys not found")
        val headers = headersBuilder().set(signer.buildName, signer.buildId).build()
        client.post(
            "$baseUrl/lector/pase",
            headers,
            fetch,
            ReaderPassRequest(capToken, sitekey).toJsonRequestBody(),
            ensureSuccess = false,
        ).use { response ->
            if (response.code == 409) throw OutdatedReaderException()
            if (!response.isSuccessful) throw response.siteError(response.apiError()?.code)
        }
        return storedReaderPass() ?: throw IOException("The site didn't hand out a reader pass")
    }

    // 409: the site rotated its reader keys, the chapter page has the new ones
    private class OutdatedReaderException : IOException("The site's reader changed, try again")

    private suspend fun requestFreeReader(chapter: SChapter, fetch: Fetch, freeReader: FreeReader): FreeReaderDto {
        ensureAccessToken()
        val slug = chapter.url.substringBeforeLast('/')
        // The site sends the number as parseFloat does
        val number = chapter.url.substringAfterLast('/').let { it.toDoubleOrNull()?.toString()?.removeSuffix(".0") ?: it }
        val body = FreeReaderRequest(slug, number, "gratis").toJsonRequestBody()
        var renewPass = false
        var refreshedToken = false
        for (attempt in 1..MAX_ATTEMPTS) {
            val retry = attempt < MAX_ATTEMPTS
            try {
                val readerSigner = signer ?: loadSigner(chapter).also { signer = it }
                readerPass(fetch, renewPass)
                val time = Clock.System.now().toEpochMilliseconds()
                val (proofName, proof) = readerSigner.proof("c", "$slug/$number", time)
                val headers = headersBuilder()
                    .set("X-Catharsis-Ws-Pub", freeReader.publicKey)
                    .set(readerSigner.buildName, readerSigner.buildId)
                    .set(proofName, proof)
                    .build()
                client.post("$baseUrl/lector/capitulo", headers, fetch, body, ensureSuccess = false).use { response ->
                    when {
                        response.isSuccessful -> return response.parseAs<FreeReaderDto>()
                        response.code == 409 && retry -> signer = null
                        else -> {
                            val code = response.apiError()?.code
                            when {
                                // The pass is gone, or was given to another IP: solve a new one
                                response.code == 403 && code == "READER_PASS_REQUIRED" && retry -> renewPass = true
                                code == "LOGIN_REQUIRED" && retry && !refreshedToken && ensureAccessToken(force = true) -> refreshedToken = true
                                code == "LOGIN_REQUIRED" -> throw LoginRequiredException()
                                else -> throw response.siteError(code)
                            }
                        }
                    }
                }
            } catch (_: OutdatedReaderException) {
                if (!retry) throw OutdatedReaderException()
                signer = null
            } catch (e: IOException) {
                // Suwayomi's CloudflareInterceptor intercepts HTTP 403 JSON responses (READER_PASS_REQUIRED / LOGIN_REQUIRED)
                // on aedexnox.com and throws CloudflareBypassException before we can inspect the body.
                if (!retry || !e.isCloudflare403()) throw e
                signer = null
                renewPass = true
                if (!refreshedToken) {
                    ensureAccessToken(force = true)
                    refreshedToken = true
                }
            }
        }
        throw IOException("Couldn't open the reader")
    }

    private fun Throwable.isCloudflare403(): Boolean = generateSequence(this) { it.cause }
        .any { it.javaClass.name.contains("CloudflareBypassException") || it.message?.contains("CloudflareBypassException") == true }

    private suspend fun loadSigner(chapter: SChapter): ReaderSigner {
        val doc = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        doc.selectFirst("[data-t][data-s]")?.let { vault ->
            return ReaderSigner("ax", vault.attr("data-t"), vault.attr("data-s"))
        }
        val hexAttrs = doc.select("[hidden]").firstNotNullOfOrNull { el ->
            el.attributes()
                .filter { it.key.startsWith("data-") && HEX_32_REGEX.matches(it.value) }
                .takeIf { it.size == 2 }
        } ?: throw IOException("Reader keys not found")
        return ReaderSigner("ax", hexAttrs[0].value, hexAttrs[1].value)
    }

    private suspend fun openReaderOnce(chapter: SChapter): Document {
        val fetch = Fetch.XHR.from("${getChapterUrl(chapter)}?modo=gratis")
        val freeReader = FreeReader()
        val free = requestFreeReader(chapter, fetch, freeReader)
        // WebSockets stay on OkHttp: Cronet can't upgrade a connection
        val wsHeaders = headersBuilder().set("Origin", baseUrl).build()
        val ready = freeReader.countdown(network.client, wsHeaders, free.wsUrl, free.wsTicket)
        return client.post(
            ready.redirectUrl!!,
            Fetch.DOCUMENT.from(getChapterUrl(chapter)),
            FormBody.Builder().add("data", ready.redirectData!!).build(),
        ).asJsoup()
    }

    private suspend fun openReader(chapter: SChapter): Document = try {
        openReaderOnce(chapter)
    } catch (e: LoginRequiredException) {
        if (sessionCookieSnapshot() == null || !ensureAccessToken(force = true)) throw e
        openReaderOnce(chapter)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val session = readerSession(openReader(chapter))
        sessionLock.withLock {
            sessions[chapter.url] = session
        }
        return List(session.pageCount) { index ->
            Page(index, url = session.readerUrl, imageUrl = session.imageUrl(index, chapter.url))
        }
    }

    private fun readerSession(reader: Document): ReaderSession {
        val lector = reader.select("script").firstNotNullOfOrNull { script ->
            LECTOR_REGEX.findAll(script.data()).firstNotNullOfOrNull { match ->
                val raw = match.groupValues[1].takeIf { it.isNotEmpty() }
                    ?.let { Base64.decode(it, Base64.DEFAULT).decodeToString() }
                    ?: match.groupValues[2]
                runCatching { raw.parseAs<LectorDto>() }.getOrNull()
            }
        } ?: throw IOException("Reader keys not found")
        val seed = reader.select("meta[content]").firstNotNullOfOrNull { el ->
            el.attr("content").takeIf { HEX_32_REGEX.matches(it) }
        } ?: reader.select("[hidden]").firstNotNullOfOrNull { el ->
            el.attributes().firstOrNull { it.key.startsWith("data-") && HEX_32_REGEX.matches(it.value) }?.value
        } ?: reader.allElements.firstNotNullOfOrNull { el ->
            el.attributes().firstOrNull { it.key.startsWith("data-") && it.key != "data-page" && HEX_32_REGEX.matches(it.value) }?.value
        } ?: lector.seed?.takeIf { HEX_32_REGEX.matches(it) }
            ?: throw IOException("Reader seed not found")
        val handles = lector.pages?.takeIf { it.isNotEmpty() }
            ?: reader.select("canvas.manga-page-canvas, canvas[data-page]").mapNotNull { canvas ->
                canvas.attributes().firstOrNull { attr ->
                    attr.key.startsWith("data-") && attr.key != "data-page" && attr.value.length > 16
                }?.value
            }.ifEmpty { throw IOException("Reader pages not found") }
        return ReaderSession(
            readerUrl = reader.location(),
            keys = VisitKeys(lector.token, seed, lector.liveKey, lector.now - Clock.System.now().toEpochMilliseconds()),
            handles = handles,
        )
    }

    private val sessions = object : LinkedHashMap<String, ReaderSession>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReaderSession>?): Boolean = size > 10
    }
    private val sessionLock = Mutex()

    // The page list Mihon caches can hold the keys of a visit the site forgot:
    // a new visit replaces it, unless another page request already made one
    private fun renewSession(chapterKey: String, staleSeed: String): ReaderSession? = runBlocking {
        sessionLock.withLock {
            sessions[chapterKey]?.takeIf { it.keys.seed != staleSeed }
                ?: readerSession(openReader(SChapter.create().apply { url = chapterKey })).also { sessions[chapterKey] = it }
        }
    }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .fetch(Fetch.XHR.from(page.url))
        .build()

    companion object {
        private const val PREF_SESSION_COOKIE = "aedex_session_cookie"
        private const val DEFAULT_SESSION_COOKIE = "__Secure-next-auth.session-token"
        private const val PASS_COOKIE = "ax_rp"
        private const val MAX_ATTEMPTS = 3
        private val HEX_32_REGEX = Regex("^[0-9a-f]{32}$")
        private val LECTOR_REGEX = Regex("""window\.\w+\s*=\s*(?:JSON\.parse\(atob\("([^"]+)"\)\)|(\{[^;]+\}))""")
        private val PACKED_VALUE_REGEX = Regex(""""packedChapters"\s*:\s*"([^"]+)"""")
        private const val FNV_OFFSET_BASIS = 0x811c9dc5.toInt()
        private const val FNV_PRIME = 0x01000193
        private const val FALLBACK_SEED = 0x9e3779b9.toInt()
    }
}

internal const val LOGIN_REQUIRED_MESSAGE = "Inicia sesión en Aedex mediante WebView (o configura la Cookie de sesión en los ajustes de Aedex)"
