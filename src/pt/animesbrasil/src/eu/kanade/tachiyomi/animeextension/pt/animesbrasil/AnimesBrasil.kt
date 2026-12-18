package eu.kanade.tachiyomi.animeextension.pt.animesbrasil

import eu.kanade.tachiyomi.animeextension.pt.animesbrasil.extractors.UniversalExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class AnimesBrasil : AnimeHttpSource() {

    override val name = "Animes Brasil"
    override val baseUrl = "https://animesbrasil.me"
    override val lang = "pt-BR"
    override val supportsLatest = true

    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ===== POPULAR =====
    override fun popularAnimeRequest(page: Int): Request = GET("$baseUrl/animes?page=$page")

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    // ===== LATEST =====
    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/animes?page=$page")

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    // ===== SEARCH =====
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val q = URLEncoder.encode(query, "UTF-8")
        return GET("$baseUrl/busca?q=$q")
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val doc = Jsoup.parse(safeBody(response), response.request.url.toString())
        val items = doc.select("div.kz-cell > a.kz-tile, div.cp-today-item > a.kz-tile")
            .mapNotNull { it.toSAnime() }
            .distinctBy { it.url }
        return AnimesPage(items, false)
    }

    // ===== HELPERS =====
    private fun safeBody(response: Response): String = response.body?.string().orEmpty()

    private fun Response.currentPage(): Int = request.url.queryParameter("page")?.toIntOrNull() ?: 1

    private fun parseListing(response: Response): AnimesPage {
        val doc = Jsoup.parse(safeBody(response), response.request.url.toString())
        val items = doc.select("div.kz-cell > a.kz-tile, div.cp-today-item > a.kz-tile")
            .mapNotNull { it.toSAnime() }
            .distinctBy { it.url }
        val page = response.currentPage()
        val hasNext = doc.select("a[href*='page=']").any { a ->
            val num = a.attr("href").substringAfter("page=", "").substringBefore("&").toIntOrNull()
            num != null && num > page
        }
        return AnimesPage(items, hasNext)
    }

    private fun Element.toSAnime(): SAnime? {
        val href = attr("href").takeIf { it.isNotBlank() } ?: return null
        if (!href.contains("/anime/")) return null
        val title = attr("title").ifBlank { text().trim() }
        val thumb = selectFirst("img")?.attr("src").orEmpty()
        return SAnime.create().apply {
            setUrlWithoutDomain(href)
            this.title = title
            thumbnail_url = thumb
        }
    }

    // ===== DETAILS =====
    override fun animeDetailsRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = Jsoup.parse(safeBody(response), response.request.url.toString())
        return SAnime.create().apply {
            title = doc.selectFirst("h1.anime-heading")?.text()
                ?.replace(Regex("\\s*-\\s*(Legendado|Dublado)\\s*$"), "")
                ?.trim()
                .orEmpty()

            thumbnail_url = doc.selectFirst("img[src*='/images/animes/poster/']")?.attr("src")
            description = doc.selectFirst("div.anime-description")?.text()?.trim()

            // GÊNEROS: bloco kz-hero-tags (confirmado no HTML)
            genre = doc.selectFirst("div.kz-hero-tags")
                ?.select("a[href*='/genero/']")
                ?.map { it.text().trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.joinToString(", ")
                ?: ""

            status = SAnime.UNKNOWN
        }
    }

    // ===== EPISODES =====
    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}")

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = Jsoup.parse(safeBody(response), response.request.url.toString())
        val episodes = mutableListOf<SEpisode>()
        val seen = mutableSetOf<String>()

        doc.select("a[href*='/episodio/']").forEach { a ->
            val href = a.attr("href")
            val match = Regex("/episodio/([^/]+)-episodio-(\\d+)").find(href) ?: return@forEach
            if (!seen.add(href)) return@forEach

            val epNum = match.groupValues[2].toFloatOrNull() ?: -1f
            val epName = if (epNum % 1.0 == 0.0 && epNum >= 0f) {
                "Episódio ${epNum.toInt()}"
            } else {
                "Episódio ${match.groupValues[2]}"
            }

            episodes.add(
                SEpisode.create().apply {
                    url = href // URL absoluta
                    name = epName
                    episode_number = epNum
                },
            )
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // ===== VIDEOS =====
    override fun videoListRequest(episode: SEpisode): Request {
        val url = if (episode.url.startsWith("http")) episode.url else "$baseUrl${episode.url}"
        return GET(url)
    }

    override fun videoListParse(response: Response): List<Video> = runBlocking {
        val body = safeBody(response)
        val embedUrls = mutableListOf<String>()

        // 1. Extrai embedUrl do JSON-LD usando indexOf (sem regex)
        var idx = body.indexOf("\"embedUrl\"")
        while (idx >= 0) {
            val colonIdx = body.indexOf(":", idx)
            if (colonIdx < 0) break
            val quoteStart = body.indexOf("\"", colonIdx)
            if (quoteStart < 0) break
            val quoteEnd = body.indexOf("\"", quoteStart + 1)
            if (quoteEnd < 0) break
            val url = body.substring(quoteStart + 1, quoteEnd).replace("\\/", "/")
            if (url.startsWith("http")) embedUrls.add(url)
            idx = body.indexOf("\"embedUrl\"", quoteEnd)
        }

        // 2. Fallback: iframes blogger no HTML
        if (embedUrls.isEmpty()) {
            var iframeIdx = body.indexOf("<iframe")
            while (iframeIdx >= 0) {
                val iframeEnd = body.indexOf(">", iframeIdx)
                if (iframeEnd < 0) break
                val iframeTag = body.substring(iframeIdx, iframeEnd)
                val srcIdx = iframeTag.indexOf("src=\"")
                if (srcIdx >= 0) {
                    val srcStart = srcIdx + 5
                    val srcEnd = iframeTag.indexOf("\"", srcStart)
                    if (srcEnd > 0) {
                        val src = iframeTag.substring(srcStart, srcEnd)
                        if (src.contains("blogger") || src.contains("blogspot")) {
                            embedUrls.add(src)
                        }
                    }
                }
                iframeIdx = body.indexOf("<iframe", iframeEnd)
            }
        }

        if (embedUrls.isEmpty()) return@runBlocking emptyList()

        val results = mutableListOf<Video>()
        embedUrls.distinct().forEachIndexed { i, src ->
            val suffix = if (embedUrls.size == 1) {
                ""
            } else if (i == 0) {
                " Principal"
            } else {
                " Alternativo ${i + 1}"
            }
            results.addAll(universalExtractor.videosFromUrl(src, headers, suffix))
        }

        // Ordena: maior resolução primeiro (1080p > 720p > 480p > 360p > HD > SD)
        val qualityOrder = mapOf(
            "1080p" to 1080,
            "720p" to 720,
            "480p" to 480,
            "360p" to 360,
            "240p" to 240,
            "HD" to 500,
            "SD" to 300,
        )

        results
            .distinctBy { "${it.url}|${it.quality}" }
            .sortedByDescending { video ->
                val q = video.quality.substringBefore(" ").trim()
                qualityOrder[q] ?: 0
            }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()
}
