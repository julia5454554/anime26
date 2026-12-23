package eu.kanade.tachiyomi.animeextension.pt.animesdigital

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.bloggerextractor.BloggerExtractor
import eu.kanade.tachiyomi.animeextension.pt.animesdigital.extractors.BloggerPostExtractor
import eu.kanade.tachiyomi.animeextension.pt.animesdigital.extractors.ProtectorExtractor
import eu.kanade.tachiyomi.animeextension.pt.animesdigital.extractors.ScriptExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.ParsedAnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import java.util.concurrent.TimeUnit

class AnimesDigital :
    ParsedAnimeHttpSource(),
    ConfigurableAnimeSource {

    override val name = "Animes Digital"
    override val lang = "pt-BR"
    override val baseUrl = "https://animesdigital.org"
    override val versionId = 12
    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder().add("Referer", "$baseUrl/")

    private val preferences by getPreferencesLazy()

    private val animesDigitalFilters by lazy { AnimesDigitalFilters(baseUrl, client, headers) }

    // === Membros abstratos da ParsedAnimeHttpSource (não usados; delegamos ao videoListParse) ===
    override fun videoListSelector(): String = throw UnsupportedOperationException()
    override fun videoFromElement(element: Element): Video = throw UnsupportedOperationException()
    override fun videoUrlParse(document: Document): String = throw UnsupportedOperationException()

    // ============================== Popular ===============================
    override fun popularAnimeRequest(page: Int): Request {
        runBlocking { animesDigitalFilters.fetchFilters() }
        return GET("$baseUrl/home", headers)
    }

    override fun popularAnimeSelector() = latestUpdatesSelector()
    override fun popularAnimeFromElement(element: Element) = latestUpdatesFromElement(element)
    override fun popularAnimeNextPageSelector() = null
    override fun popularAnimeParse(response: Response) = super.popularAnimeParse(response).distinctByTitle()

    // =============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int): Request {
        runBlocking { animesDigitalFilters.fetchFilters() }
        return GET("$baseUrl/lancamentos01/page/$page/", headers)
    }

    override fun latestUpdatesSelector() = "div.b_flex > div.itemE > a"

    override fun latestUpdatesFromElement(element: Element) = SAnime.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        thumbnail_url = element.selectFirst("img")?.let {
            it.attr("data-lazy-src").ifEmpty { it.attr("src") }
        }
        title = element.selectFirst("span.title_anime")?.text().orEmpty()
    }

    override fun latestUpdatesNextPageSelector() = "ul > li.next"

    override fun latestUpdatesParse(response: Response) = super.latestUpdatesParse(response).distinctByTitle()

    private fun AnimesPage.distinctByTitle() = AnimesPage(animes.distinctBy { it.title }, hasNextPage)

    // =============================== Search ===============================
    override fun getFilterList(): AnimeFilterList = animesDigitalFilters.getFilterList()

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        runBlocking { animesDigitalFilters.fetchFilters() }

        if (query.startsWith("https://")) {
            val url = query.toHttpUrl()
            if (url.host != baseUrl.toHttpUrl().host) {
                throw Exception("Unsupported url")
            }
        }

        val params = runCatching { animesDigitalFilters.getSearchParameters(filters) }
            .getOrElse { AnimesDigitalFilters.FilterSearchParams() }

        val body = FormBody.Builder().apply {
            add("type", "lista")
            add("limit", "30")
            if (searchToken.isNotEmpty()) add("token", searchToken)
            if (query.isNotEmpty()) add("search", query)
            add("pagina", "$page")

            val filterData = baseUrl.toHttpUrl().newBuilder().apply {
                addQueryParameter("type_url", params.type)
                addQueryParameter("filter_audio", params.audio)
                addQueryParameter("filter_letter", params.initialLetter)
                addQueryParameter("filter_order", params.orderBy)
            }.build().encodedQuery.orEmpty()

            val genres = params.genres.joinToString { "\"$it\"" }
            val delgenres = params.deletedGenres.joinToString { "\"$it\"" }

            add(
                "filters",
                """{"filter_data": "$filterData", "filter_genre_add": [$genres], "filter_genre_del": [$delgenres]}""",
            )
        }.build()

        return POST("$baseUrl/func/listanime", body = body, headers = headers)
    }

    override fun searchAnimeSelector() = "div.itemA > a"

    override fun searchAnimeFromElement(element: Element) = latestUpdatesFromElement(element)

    override fun searchAnimeParse(response: Response): AnimesPage = runCatching {
        val data = response.parseAs<SearchResponseDto>()
        val animes = data.results.map(Jsoup::parseBodyFragment)
            .mapNotNull { it.selectFirst(searchAnimeSelector()) }
            .map(::searchAnimeFromElement)
        val hasNext = data.totalPage > data.page
        AnimesPage(animes, hasNext)
    }.getOrElse { AnimesPage(emptyList(), false) }

    @Serializable
    class SearchResponseDto(
        val results: List<String>,
        val page: Int,
        @SerialName("total_page") val totalPage: Int,
    )

    override fun searchAnimeNextPageSelector() = throw UnsupportedOperationException()

    private val searchToken: String by lazy {
        runCatching {
            client.newCall(GET("$baseUrl/animes-legendados-online001", headers))
                .execute()
                .useAsJsoup()
                .selectFirst("div.menu_filter_box")
                ?.attr("data-secury")
                ?.ifEmpty { null }
        }.getOrNull().orEmpty()
    }

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document) = SAnime.create().apply {
        val doc = getRealDoc(document)
        setUrlWithoutDomain(doc.location())
        thumbnail_url = doc.selectFirst("div.poster > img")?.let {
            it.attr("data-lazy-src").ifEmpty { it.attr("src") }
        }

        val pageText = doc.text()
        status = when {
            pageText.contains("Em Lançamento", ignoreCase = true) -> SAnime.ONGOING
            pageText.contains("Completo", ignoreCase = true) -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }

        with(doc.selectFirst("div.crw > div.dados")!!) {
            artist = getInfo("Estúdio")
            author = getInfo("Autor") ?: getInfo("Diretor")

            title = selectFirst("h1")?.text().orEmpty()
            genre = select("div.genre a").eachText().joinToString()

            description = selectFirst("div.sinopse")?.text()
        }
    }

    // ============================== Episodes ==============================
    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = getRealDoc(response.useAsJsoup())
        val episodes = mutableListOf<SEpisode>()
        episodes += doc.select(episodeListSelector()).map(::episodeFromElement)
        val lastPage = doc.selectFirst("ul.content-pagination > li:nth-last-child(2) > a")
            ?.text()?.toIntOrNull()
        if (lastPage != null && lastPage >= 2) {
            for (i in 2..lastPage) {
                val request = GET(doc.location() + "/page/$i", headers)
                val res = runBlocking { client.newCall(request).awaitSuccess() }
                val pageDoc = res.useAsJsoup()
                episodes += pageDoc.select(episodeListSelector()).map(::episodeFromElement)
            }
        }
        return episodes
    }

    override fun episodeListSelector() = "div.item_ep > a"

    override fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        name = element.selectFirst("div.title_anime")?.text().orEmpty()
        episode_number = name.substringAfterLast(" ").toFloatOrNull() ?: 1F
        date_upload = element.selectFirst("div.date")?.text()?.let { parseDate(it) } ?: 0L
    }

    // ============================ Video Links =============================
    override fun videoListParse(response: Response): List<Video> = runBlocking {
        val document = response.useAsJsoup()
        val player = document.selectFirst("div#player") ?: return@runBlocking emptyList()
        val out = mutableListOf<Video>()
        player.select("div.tab-video").forEachIndexed { index, tab ->
            val tabName = document.select("li[data-tab], a[href]")
                .firstOrNull { (it.attr("data-tab").ifEmpty { it.attr("href") }) == "#${tab.id()}" }
                ?.text()
                ?.takeIf(String::isNotBlank) ?: "Server ${index + 1}"
            tab.select(videoSelector).forEach { element ->
                runCatching {
                    out += videosFromElement(element, tabName)
                }.onFailure {
                    println("[AnimesDigital] videoListParse fail: hoster=$tabName msg=${it.message}")
                }
            }
        }
        out.distinctBy { it.videoUrl }
    }

    private val protectorExtractor by lazy { ProtectorExtractor(client, headers) }
    private val bloggerExtractor by lazy { BloggerExtractor(client) }
    private val bloggerPostExtractor by lazy { BloggerPostExtractor(client, headers) }

    private suspend fun videosFromElement(element: Element, prefix: String): List<Video> = when (element.tagName()) {
        "iframe" -> videosFromEmbedUrl(
            element.absUrl("data-lazy-src").ifEmpty { element.absUrl("src") },
            prefix,
        )

        "script" -> ScriptExtractor.videosFromScript(element.data(), headers, prefix)

        "a" -> protectorExtractor.embedUrlFromUrl(element.absUrl("href"))
            ?.let { videosFromEmbedUrl(it, prefix) }
            .orEmpty()

        else -> emptyList()
    }

    private suspend fun videosFromEmbedUrl(url: String, prefix: String): List<Video> = when {
        "blogger.com" in url || "blogspot" in url ->
            bloggerPostExtractor.videosFromUrl(url)
                .ifEmpty { bloggerExtractor.videosFromUrl(url, headers) }

        url.contains("/aHR0cHM6Ly9") ->
            bloggerPostExtractor.videosFromUrl(url)

        "anivideo.net" in url -> videosFromAniVideo(url)

        else -> {
            val doc = client.newCall(GET(url, headers)).awaitSuccess().useAsJsoup()
            doc.select(videoSelector).flatMap { videosFromElement(it, prefix) }
        }
    }

    private suspend fun videosFromAniVideo(url: String): List<Video> {
        val playerHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Sec-Fetch-Dest", "iframe")
            .set("Sec-Fetch-Mode", "navigate")
            .set("Sec-Fetch-Site", "cross-site")
            .build()

        val document = client.newCall(GET(url, playerHeaders)).awaitSuccess().useAsJsoup()
        return document.select("script:containsData(sources:)")
            .flatMap { script ->
                ScriptExtractor.videosFromScript(script.data(), headers, "AniVideo - FHD")
            }
            .distinctBy { it.videoUrl }
    }

    private val scriptSelectors = listOf("eval", "player.src", "this.src", "sources:")
        .joinToString { "script:containsData($it):not(:containsData(/bg.mp4))" }

    private val videoSelector = "iframe, a.ad-protected-cover, $scriptSelectors"

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRIES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================= Utilities ==============================
    private fun getRealDoc(document: Document): Document = document.selectFirst("div.subitem > a:contains(menu)")?.let { link ->
        runBlocking {
            client.newCall(GET(link.attr("href"), headers))
                .execute()
                .useAsJsoup()
        }
    } ?: document

    private fun Element.getInfo(key: String): String? = selectFirst("div.info:has(span:containsOwn($key))")?.run {
        ownText().takeUnless { it.isEmpty() || it == "?" }
    }

    private fun parseDate(date: String): Long {
        return try {
            val normalized = date.lowercase(Locale.ROOT).trim()
            val match = RELATIVE_DATE_REGEX.find(normalized) ?: return 0L
            val amount = match.groupValues[1].toLongOrNull() ?: return 0L
            val unit = match.groupValues[2]

            val millis = when {
                unit.startsWith("dia") -> TimeUnit.DAYS.toMillis(amount)
                unit.startsWith("semana") -> TimeUnit.DAYS.toMillis(amount * 7)
                unit.startsWith("mes") -> TimeUnit.DAYS.toMillis(amount * 30)
                unit.startsWith("mês") -> TimeUnit.DAYS.toMillis(amount * 30)
                unit.startsWith("ano") -> TimeUnit.DAYS.toMillis(amount * 365)
                else -> 0L
            }

            System.currentTimeMillis() - millis
        } catch (_: Throwable) {
            0L
        }
    }

    companion object {
        const val PREFIX_SEARCH = "id:"

        private val RELATIVE_DATE_REGEX = Regex("""(\d+)\s+(\S+)""")

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Qualidade preferida"
        private const val PREF_QUALITY_DEFAULT = "720p"
        private val PREF_QUALITY_ENTRIES = arrayOf("360p", "480p", "720p")
    }
}
