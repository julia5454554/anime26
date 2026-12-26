package eu.kanade.tachiyomi.animeextension.pt.animeshentaitv

import eu.kanade.tachiyomi.animeextension.pt.animeshentaitv.extractors.DESKTOP_UA
import eu.kanade.tachiyomi.animeextension.pt.animeshentaitv.extractors.VideoExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class AnimesHentaiTv : AnimeHttpSource() {

    override val name = "Animes Hentai TV"
    override val baseUrl = "https://animeshentai.tv"
    override val lang = "pt-BR"
    override val supportsLatest = true

    private val videoExtractor by lazy { VideoExtractor(client) }

    private val ajaxUrl get() = "$baseUrl/wp-admin/admin-ajax.php"

    private val epNumberRegex = Regex("""Epis[oó]dio\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val titleSuffixRegex = Regex("""\s*-\s*Animes Hentai\s*$""", RegexOption.IGNORE_CASE)
    private val sectionTitleRegex = Regex(
        """<h3[^>]*class=["'][^"']*section-title[^"']*["'][^>]*>(.*?)</h3>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    override fun headersBuilder() = super.headersBuilder()
        .set("User-Agent", DESKTOP_UA)
        .add("Referer", "$baseUrl/")

    // ================= POPULAR (séries) =================

    override fun popularAnimeRequest(page: Int): Request = ajaxRequest(
        "action" to "cpt_archive_custom_hentais",
        "page" to page.toString(),
    )

    override fun popularAnimeParse(response: Response): AnimesPage = parseAjaxListing(response, "/hentais/")

    // ================= LATEST (episódios) =================

    override fun latestUpdatesRequest(page: Int): Request = ajaxRequest(
        "action" to "cpt_archive_custom_eps",
        "page" to page.toString(),
    )

    override fun latestUpdatesParse(response: Response): AnimesPage = parseAjaxListing(response, "/episodios/")

    // ================= SEARCH =================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request = ajaxRequest(
        "action" to "list_series_advanced",
        "pageList" to page.toString(),
        "letter" to "",
        "search" to query,
        "order" to "asc",
        "min" to "1985",
        "max" to "2030",
        "genres" to "[]",
        "studio" to "[]",
        "quality" to "[]",
        "censorship" to "",
    )

    override fun searchAnimeParse(response: Response): AnimesPage = parseAdvancedListing(response)

    // ================= DETAILS =================

    override fun animeDetailsRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val body = response.body?.string().orEmpty()
        val pageUrl = response.request.url.toString()
        val doc = Jsoup.parse(body, pageUrl)
        val isEpisode = response.request.url.encodedPath.contains("/episodios/")

        return SAnime.create().apply {
            setUrlWithoutDomain(response.request.url.toString())
            if (isEpisode) {
                title = doc.selectFirst("h1.entry-title")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
                        .replace(titleSuffixRegex, "")
                thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
                description = doc.selectFirst("div.post-description")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: doc.selectFirst("meta[name=description]")?.attr("content")
                genre = doc.select("div.gen-list-post a").joinToString(", ") { it.text().trim() }
            } else {
                title = doc.selectFirst("h3.section-title")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
                        .replace(titleSuffixRegex, "")
                thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
                description = doc.selectFirst("meta[name=description]")?.attr("content")
            }
            status = SAnime.UNKNOWN
        }
    }

    // ================= EPISODES =================

    override fun episodeListRequest(anime: SAnime): Request = GET("$baseUrl${anime.url}", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val body = response.body?.string().orEmpty()
        val pageUrl = response.request.url.toString()
        val doc = Jsoup.parse(body, pageUrl)

        if (response.request.url.encodedPath.contains("/episodios/")) {
            return singleEpisode(doc, pageUrl)
        }

        val rawSerieName = extractRawSeriesName(body, doc) ?: return emptyList()
        for (candidate in nameCandidates(rawSerieName)) {
            val episodes = fetchSeriesEpisodes(candidate)
            if (episodes.isNotEmpty()) return episodes.reversed()
        }
        return emptyList()
    }

    // ================= VIDEOS =================

    override fun videoListRequest(episode: SEpisode): Request = GET(episode.url, headers)

    override fun videoListParse(response: Response): List<Video> {
        val body = response.body?.string().orEmpty()
        val pageUrl = response.request.url.toString()
        val doc = Jsoup.parse(body, pageUrl)

        if (doc.selectFirst(".block-video-content") != null || body.contains("Conteúdo Bloqueado")) {
            return emptyList()
        }

        val iframes = doc.select("div.player_animesh iframe.metaframe[src], div.player_animesh iframe[src]")
            .mapNotNull { element ->
                val rawSrc = element.attr("src").trim().ifBlank { element.attr("data-src").trim() }
                rawSrc.takeIf { it.isNotBlank() }?.let {
                    when {
                        it.startsWith("//") -> "https:$it"
                        it.startsWith("/") -> "$baseUrl$it"
                        else -> it
                    }
                }
            }
            .distinct()

        if (iframes.isEmpty()) return emptyList()

        val videos = mutableListOf<Video>()
        iframes.forEachIndexed { index, iframeUrl ->
            val suffix = when {
                iframes.size == 1 -> ""
                index == 0 -> " Principal"
                else -> " Alternativo ${index + 1}"
            }
            val extracted = runCatching {
                videoExtractor.videosFromUrl(iframeUrl, pageUrl, suffix)
            }.getOrDefault(emptyList())
            videos.addAll(extracted)
        }

        return videos.distinctBy { "${it.url}|${it.quality}" }
    }

    // ================= HELPERS =================

    private fun ajaxRequest(vararg fields: Pair<String, String>): Request {
        val body = FormBody.Builder().apply {
            fields.forEach { (key, value) -> add(key, value) }
        }.build()
        return Request.Builder()
            .url(ajaxUrl)
            .headers(headers)
            .post(body)
            .build()
    }

    private fun parseAjaxListing(response: Response, expectedPath: String): AnimesPage {
        val body = response.body?.string().orEmpty()
        val listHtml = runCatching {
            JSONObject(body).getJSONObject("data").getString("list")
        }.getOrDefault("")
        if (listHtml.isBlank()) return AnimesPage(emptyList(), false)

        val doc = Jsoup.parse(listHtml, baseUrl)
        val items = doc.select("a:has(div.card-box-series)")
            .mapNotNull { it.toSAnime(expectedPath) }
        return AnimesPage(items, hasNextPage(doc))
    }

    private fun parseAdvancedListing(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) return AnimesPage(emptyList(), false)

        val doc = Jsoup.parse(body, baseUrl)
        val cards = doc.select("a:has(div.card-list)").toMutableList()
        if (cards.isEmpty()) {
            // fallback: div.card-list fora do <a> ou card dentro do container de resultados
            val listDoc = doc.selectFirst("div.box-card-list") ?: doc
            listDoc.select("div.card-list").forEach { card ->
                val anchor = card.closest("a") ?: card.selectFirst("a[href]")
                if (anchor != null && anchor !in cards) cards.add(anchor)
            }
        }
        if (cards.isEmpty()) {
            doc.select("div.box-card-list a[href*='/episodios/'], div.box-card-list a[href*='/hentais/']")
                .forEach { anchor -> if (anchor !in cards) cards.add(anchor) }
        }

        val items = cards.mapNotNull { it.toSAnime(null) }.distinctBy { it.url }
        return AnimesPage(items, hasNextPage(doc))
    }

    private fun Element.toSAnime(expectedPath: String?): SAnime? {
        val href = absUrl("href").ifBlank { attr("href") }.trim()
        if (href.isBlank()) return null
        if (expectedPath != null) {
            if (!href.contains(expectedPath)) return null
        } else if (!href.contains("/episodios/") && !href.contains("/hentais/")) {
            return null
        }

        val cardTitle = selectFirst(".title")?.text()?.trim().orEmpty()
            .ifBlank { selectFirst(".title-card-grid h1, h1[title]")?.text()?.trim().orEmpty() }
            .ifBlank { selectFirst("h1")?.text()?.trim().orEmpty() }
            .ifBlank { attr("title").trim() }
        val thumb = selectFirst("img")?.let { img ->
            img.absUrl("src").ifBlank { img.attr("src") }.trim()
        }.orEmpty()

        return SAnime.create().apply {
            setUrlWithoutDomain(href)
            title = cardTitle
            thumbnail_url = thumb
        }
    }

    private fun Element.toSEpisode(): SEpisode? {
        val href = absUrl("href").ifBlank { attr("href") }.trim()
        if (href.isBlank() || !href.contains("/episodios/")) return null

        val cardTitle = selectFirst(".title")?.text()?.trim().orEmpty()
            .ifBlank { attr("title").trim() }
        val epNum = epNumberRegex.find(cardTitle)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
        val cleanName = if (epNum != -1f) formatEpisodeName(epNum) else cardTitle

        return SEpisode.create().apply {
            url = href
            name = cleanName
            episode_number = epNum
        }
    }

    private fun singleEpisode(doc: Document, pageUrl: String): List<SEpisode> {
        val rawTitle = doc.selectFirst("h1.entry-title")?.text()?.trim().orEmpty()
            .ifBlank { "Episódio" }
        val epNum = epNumberRegex.find(rawTitle)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
        val cleanName = if (epNum != -1f) {
            formatEpisodeName(epNum)
        } else {
            rawTitle.replace(" Online", "").trim()
        }

        return listOf(
            SEpisode.create().apply {
                url = pageUrl
                name = cleanName
                episode_number = epNum
            },
        )
    }

    private fun extractRawSeriesName(body: String, doc: Document): String? {
        val titles = sectionTitleRegex.findAll(body)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotBlank() }
            .toList()
        if (titles.isEmpty()) return null

        val expectedTitle = doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
            .replace(titleSuffixRegex, "")
            .trim()
        if (expectedTitle.isNotBlank()) {
            titles.firstOrNull { raw ->
                Jsoup.parse(raw).text().trim() == expectedTitle
            }?.let { return it }
        }
        return titles.first()
    }

    private fun nameCandidates(rawName: String): List<String> {
        val candidates = mutableListOf(rawName)

        val decoded = Jsoup.parse(rawName).text().trim()
        if (decoded.isNotBlank() && decoded !in candidates) candidates.add(decoded)

        val entityNormalized = rawName
            .replace("&#8217;", "’")
            .replace("&#8216;", "‘")
            .replace("&#8220;", "“")
            .replace("&#8221;", "”")
            .replace("&#039;", "'")
            .replace("&amp;", "&")
        if (entityNormalized.isNotBlank() && entityNormalized !in candidates) {
            candidates.add(entityNormalized)
        }

        val numericEntities = decoded.replace(Regex("[^\\x00-\\x7F]")) { "&#${it.value.toInt()};" }
        if (numericEntities.isNotBlank() && numericEntities !in candidates) {
            candidates.add(numericEntities)
        }

        val asciiApostrophe = decoded.replace('’', '\'').replace('‘', '\'')
        if (asciiApostrophe.isNotBlank() && asciiApostrophe !in candidates) {
            candidates.add(asciiApostrophe)
        }
        return candidates
    }

    private fun fetchSeriesEpisodes(serieName: String): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        var page = 1
        var lastPage = 1

        do {
            val request = ajaxRequest(
                "action" to "cpt_eps_custom_hentais",
                "page" to page.toString(),
                "serie_hentai" to serieName,
            )
            val body = runCatching {
                client.newCall(request).execute().use { it.body?.string().orEmpty() }
            }.getOrDefault("")
            val listHtml = runCatching {
                JSONObject(body).getJSONObject("data").getString("list")
            }.getOrDefault("")
            if (listHtml.isBlank()) break

            val doc = Jsoup.parse(listHtml, baseUrl)
            val pageEpisodes = doc.select("a:has(div.card-box-series)")
                .mapNotNull { it.toSEpisode() }
            if (pageEpisodes.isEmpty()) break

            episodes.addAll(pageEpisodes)

            val maxPage = doc.select("nav.pagination-tax [data-numbers]")
                .mapNotNull { it.attr("data-numbers").toIntOrNull() }
                .maxOrNull()
            if (maxPage != null && maxPage > page) {
                lastPage = maxPage
                page++
            } else {
                break
            }
        } while (page <= lastPage && page <= 50)

        return episodes
    }

    private fun hasNextPage(doc: Document): Boolean {
        val current = doc.selectFirst("nav.pagination-tax .page-numbers.current")
            ?.text()?.trim()?.toIntOrNull()
        val maxPage = doc.select("nav.pagination-tax [data-numbers]")
            .mapNotNull { it.attr("data-numbers").toIntOrNull() }
            .maxOrNull() ?: return false
        return if (current != null) maxPage > current else maxPage > 1
    }

    private fun formatEpisodeName(epNum: Float): String = if (epNum == epNum.toInt().toFloat()) {
        "Episódio ${epNum.toInt()}"
    } else {
        "Episódio $epNum"
    }
}
