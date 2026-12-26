package eu.kanade.tachiyomi.animeextension.pt.animeshentaitv.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

class VideoExtractor(private val client: OkHttpClient) {

    fun videosFromUrl(url: String, referer: String, suffix: String = ""): List<Video> = when {
        url.contains("hentaikai.net", ignoreCase = true) -> extractHentaiKai(url, referer, suffix)
        url.contains("hzcorp.", ignoreCase = true) -> extractHzCorp(url, referer, suffix)
        isDirectVideo(url) -> listOf(Video(url, inferQuality(url) + suffix, url, streamHeaders(referer)))
        else -> extractGeneric(url, referer, suffix)
    }

    private fun extractHentaiKai(playerUrl: String, referer: String, suffix: String): List<Video> {
        val page = fetch(
            Request.Builder()
                .url(playerUrl)
                .headers(
                    Headers.Builder()
                        .set("User-Agent", DESKTOP_UA)
                        .set("Referer", referer)
                        .build(),
                )
                .build(),
        )
        if (page.isBlank()) return emptyList()

        val tokens = Regex("""idS\s*=\s*["']([0-9A-Fa-f]+)["']""")
            .findAll(page)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        if (tokens.isEmpty()) return emptyList()

        val apiHeaders = Headers.Builder()
            .set("User-Agent", DESKTOP_UA)
            .set("Referer", playerUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val videoHeaders = Headers.Builder()
            .set("User-Agent", DESKTOP_UA)
            .set("Referer", "https://player.hentaikai.net/")
            .build()

        val videos = mutableListOf<Video>()
        tokens.forEach { token ->
            val request = Request.Builder()
                .url("https://player.hentaikai.net/CallEpi")
                .headers(apiHeaders)
                .post(FormBody.Builder().add("idS", token).build())
                .build()
            val raw = fetch(request).filterNot { it.isWhitespace() }
            if (raw.isEmpty() || raw.length % 2 != 0) return@forEach
            if (!raw.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return@forEach

            val decoded = runCatching { String(hexToBytes(raw), Charsets.UTF_8) }.getOrNull()
                ?: return@forEach
            val array = runCatching { JSONObject(decoded).optJSONArray("video") }.getOrNull()
                ?: return@forEach
            if (array.length() == 0) return@forEach

            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val file = item.optString("file").trim()
                if (file.isBlank()) continue
                val label = item.optString("label").trim().ifBlank { "HD" }
                val quality = if (array.length() > 1) "$label$suffix" else label + suffix
                videos.add(Video(file, quality, file, videoHeaders))
            }
        }

        return videos.distinctBy { "${it.url}|${it.quality}" }
    }

    // Player antigo: pagina com #token chama /api/public/resolve; hoje o serviço
    // retorna {"ok":false,"error":"not found"} mas a tentativa fica pronta se voltar.
    private fun extractHzCorp(playerUrl: String, referer: String, suffix: String): List<Video> {
        val token = playerUrl.substringAfter("#", "").trim()
        if (token.isBlank()) return emptyList()
        val host = playerUrl.substringAfter("://", "").substringBefore("/").trim()
        if (host.isBlank()) return emptyList()

        val headers = Headers.Builder()
            .set("User-Agent", DESKTOP_UA)
            .set("Referer", "https://$host/")
            .set("X-Forwarded-Host", host)
            .set("Accept", "application/json")
            .build()
        val apiUrl = "https://$host/api/public/resolve?file1=$token&host=$host"
        val body = fetch(Request.Builder().url(apiUrl).headers(headers).build())
        val resolved = runCatching { JSONObject(body).optString("url") }.getOrDefault("")
        if (resolved.isBlank() || !isDirectVideo(resolved)) return emptyList()

        return listOf(
            Video(resolved, inferQuality(resolved) + suffix, resolved, streamHeaders(referer)),
        )
    }

    private fun extractGeneric(playerUrl: String, referer: String, suffix: String): List<Video> {
        val headers = Headers.Builder()
            .set("User-Agent", DESKTOP_UA)
            .set("Referer", referer)
            .build()
        val body = fetch(Request.Builder().url(playerUrl).headers(headers).build())
        if (body.isBlank()) return emptyList()

        val urls = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(body)
            .map { it.value }
            .filterNot { isAdUrl(it) }
            .distinct()
            .toList()
        return urls.map { url ->
            Video(url, inferQuality(url) + suffix, url, streamHeaders(playerUrl))
        }
    }

    private fun fetch(request: Request): String = runCatching {
        client.newCall(request).execute().use { response ->
            response.body?.string().orEmpty()
        }
    }.getOrDefault("")

    private fun streamHeaders(referer: String): Headers = Headers.Builder()
        .set("User-Agent", DESKTOP_UA)
        .set("Referer", referer)
        .build()

    private fun isDirectVideo(url: String): Boolean {
        val u = url.lowercase()
        return u.contains(".m3u8") || u.contains(".mp4")
    }

    private fun isAdUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("pre-roll") || u.contains("preroll") ||
            u.contains("/ads/") || u.contains("/ad/") || u.contains("doubleclick") ||
            u.contains("/vast")
    }

    private fun inferQuality(url: String): String {
        val u = url.lowercase()
        return when {
            u.contains("1080p") || u.contains("/1080/") -> "1080p"
            u.contains("720p") || u.contains("/720/") -> "720p"
            u.contains("480p") || u.contains("/480/") -> "480p"
            u.contains("360p") || u.contains("/360/") -> "360p"
            else -> "HD"
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val result = ByteArray(hex.length / 2)
        for (i in result.indices) {
            val high = Character.digit(hex[i * 2], 16)
            val low = Character.digit(hex[i * 2 + 1], 16)
            result[i] = ((high shl 4) or low).toByte()
        }
        return result
    }
}
