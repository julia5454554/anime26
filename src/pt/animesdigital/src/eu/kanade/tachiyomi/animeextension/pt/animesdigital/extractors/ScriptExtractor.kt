package eu.kanade.tachiyomi.animeextension.pt.animesdigital.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.lib.unpacker.Unpacker
import okhttp3.Headers

object ScriptExtractor {
    private val SOURCE_URL_REGEX = Regex(
        """(?is)\b(?:file|src)\s*:\s*(?:function\s*\([^)]*\)\s*\{.*?\breturn\s*|(?:this|player|jw)\.(?:src|file)\s*\(\s*|=>\s*)?(?:"([^"]+)"|'([^']+)'|([^\s,}]+))""",
    )
    private val SOURCE_TITLE_REGEX = Regex(
        """(?is)\b(?:label|quality)\s*:\s*(?:"([^"]+)"|'([^']+)'|(\d+)(?:\s*p)?)""",
    )
    private val JS_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")

    fun videosFromScript(
        scriptData: String,
        headers: Headers,
        defaultTitle: String = "Animes Digital",
    ): List<Video> {
        val script = when {
            "eval(function" in scriptData -> Unpacker.unpack(scriptData)
            else -> scriptData
        }.ifEmpty { null } ?: return emptyList()

        return extractSourceObjects(script)
            .mapNotNull { source ->
                val url = extractSourceUrl(source) ?: return@mapNotNull null
                val title = extractSourceTitle(source)?.takeIf(String::isNotBlank) ?: defaultTitle

                Video(
                    url = url,
                    quality = title,
                    videoUrl = url,
                )
            }
            .distinctBy { it.videoUrl }
    }

    private fun extractSourceObjects(script: String): List<String> {
        val objects = mutableListOf<String>()
        var searchIndex = 0

        while (true) {
            val sourcesIndex = script.indexOf("sources:", searchIndex, ignoreCase = true)
            if (sourcesIndex < 0) break

            val arrayStart = script.indexOf('[', sourcesIndex)
            if (arrayStart < 0) break

            val arrayEnd = findClosingDelimiter(script, arrayStart, '[', ']') ?: break
            objects += extractObjects(script.substring(arrayStart + 1, arrayEnd))
            searchIndex = arrayEnd + 1
        }

        return objects
    }

    private fun extractObjects(content: String): List<String> {
        val objects = mutableListOf<String>()
        var searchIndex = 0

        while (true) {
            val objectStart = content.indexOf('{', searchIndex)
            if (objectStart < 0) break

            val objectEnd = findClosingDelimiter(content, objectStart, '{', '}') ?: break
            objects += content.substring(objectStart + 1, objectEnd)
            searchIndex = objectEnd + 1
        }

        return objects
    }

    private fun findClosingDelimiter(text: String, start: Int, opening: Char, closing: Char): Int? {
        var depth = 0
        var quote: Char? = null
        var escaped = false

        for (index in start until text.length) {
            val character = text[index]
            if (quote != null) {
                if (escaped) {
                    escaped = false
                } else if (character == '\\') {
                    escaped = true
                } else if (character == quote) {
                    quote = null
                }
                continue
            }

            if (character == '"' || character == '\'' || character == '`') {
                quote = character
                continue
            }

            when (character) {
                opening -> depth++
                closing -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }

        return null
    }

    private fun extractSourceUrl(source: String): String? {
        val match = SOURCE_URL_REGEX.find(source) ?: return null
        val rawUrl = match.groupValues.drop(1).firstOrNull(String::isNotBlank) ?: return null

        return rawUrl.decodeJavascriptEscapes()
            .let { if (it.startsWith("//")) "https:$it" else it }
            .takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun extractSourceTitle(source: String): String? {
        val match = SOURCE_TITLE_REGEX.find(source) ?: return null
        val doubleQuotedTitle = match.groupValues[1]
        val singleQuotedTitle = match.groupValues[2]
        val numericTitle = match.groupValues[3]

        return when {
            doubleQuotedTitle.isNotBlank() -> doubleQuotedTitle.withQualitySuffix()
            singleQuotedTitle.isNotBlank() -> singleQuotedTitle.withQualitySuffix()
            numericTitle.isNotBlank() -> "${numericTitle}p"
            else -> null
        }
    }

    private fun String.decodeJavascriptEscapes(): String = replace("\\/", "/").replace(JS_ESCAPE_REGEX) { match ->
        match.groupValues[1].toInt(16).toChar().toString()
    }

    private fun String.withQualitySuffix(): String = if (isNotEmpty() && all(Char::isDigit)) "${this}p" else this
}
