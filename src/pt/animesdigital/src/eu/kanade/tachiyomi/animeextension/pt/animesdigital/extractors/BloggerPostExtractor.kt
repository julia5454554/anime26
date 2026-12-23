package eu.kanade.tachiyomi.animeextension.pt.animesdigital.extractors

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.bodyString
import keiyoushi.utils.useAsJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Extracts videos from the Blogger post used by Animes Digital's fallback player.
 *
 * The site hides the post URL in a Base64 path segment and appends the zero-based episode
 * index, for example:
 * `https://animesdigital.org/<base64-post>/6/bg.mp4`.
 */
class BloggerPostExtractor(
    private val client: OkHttpClient,
    private val headers: Headers,
) {

    suspend fun videosFromUrl(url: String): List<Video> {
        val videoPageUrl = resolveVideoPageUrl(url) ?: return emptyList()
        val body = client.newCall(GET(videoPageUrl, headers)).awaitSuccess().bodyString()
        return extractVideos(body)
    }

    private suspend fun resolveVideoPageUrl(url: String): String? {
        val httpUrl = runCatching { url.toHttpUrl() }.getOrNull() ?: return null

        if (httpUrl.host == "www.blogger.com" && httpUrl.encodedPath == "/video.g") {
            return url
        }

        val segments = httpUrl.pathSegments
        val encodedPostIndex = segments.indexOfFirst { segment -> decodePostUrl(segment) != null }
        if (encodedPostIndex >= 0) {
            val postUrl = decodePostUrl(segments[encodedPostIndex]) ?: return null
            val videoIndex = segments.getOrNull(encodedPostIndex + 1)?.toIntOrNull() ?: return null
            return selectVideoFromPost(postUrl, videoIndex)
        }

        if (isBloggerHost(httpUrl.host)) {
            return selectVideoFromPost(url, 0)
        }

        return null
    }

    private suspend fun selectVideoFromPost(postUrl: String, videoIndex: Int): String? {
        val document = client.newCall(GET(postUrl, headers)).awaitSuccess().useAsJsoup()
        return document.select(BLOGGER_VIDEO_SELECTOR)
            .getOrNull(videoIndex)
            ?.absUrl("src")
    }

    private fun decodePostUrl(segment: String): String? {
        val normalized = segment.replace('-', '+').replace('_', '/')
        val padded = normalized.padEnd((normalized.length + 3) / 4 * 4, '=')
        val decoded = runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val host = runCatching { decoded.toHttpUrl().host }.getOrNull() ?: return null
        return decoded.takeIf { isBloggerHost(host) }
    }

    private fun isBloggerHost(host: String): Boolean = host == "blogger.com" || host.endsWith(".blogger.com") ||
        host == "blogspot.com" || host.endsWith(".blogspot.com")

    private fun extractVideos(body: String): List<Video> {
        val normalizedBody = body.replace("\u0026quot;", "\"").replace("\\\"", "\"")

        return FORMAT_REGEX.findAll(normalizedBody)
            .mapNotNull { match ->
                val itag = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val videoUrl = match.groupValues[2].decodeUnicodeEscapes()
                    .takeIf { it.startsWith("https://") && "googlevideo.com" in it }
                    ?: return@mapNotNull null

                Video(
                    url = videoUrl,
                    quality = "Blogger - ${qualityFromItag(itag)}",
                    videoUrl = videoUrl,
                )
            }
            .distinctBy { it.videoUrl }
            .toList()
    }

    private fun qualityFromItag(itag: Int): String = when (itag) {
        18 -> "360p"
        22 -> "720p"
        37, 59, 78 -> "1080p"
        else -> "Auto"
    }

    private fun String.decodeUnicodeEscapes(): String = UNICODE_ESCAPE_REGEX.replace(this) { match ->
        match.groupValues[1].toInt(16).toChar().toString()
    }

    companion object {
        private const val BLOGGER_VIDEO_SELECTOR = "iframe[src*='blogger.com/video.g']"

        private val FORMAT_REGEX = Regex(
            "\"itag\"\\s*:\\s*(\\d+)\\s*,\\s*\"url\"\\s*:\\s*\"(https://[^\"]+)\"",
        )
        private val UNICODE_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")
    }
}
