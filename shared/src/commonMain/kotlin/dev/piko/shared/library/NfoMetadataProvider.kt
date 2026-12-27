package dev.piko.shared.library

import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.util.putIfAbsentCompat
import kotlin.time.Clock

/**
 * Pure-Kotlin XML parser & [MetadataProvider] for standard Kodi / Emby / Jellyfin `.nfo` files
 * (`<movie>`, `<tvshow>`, `<episodedetails>`, `<musicvideo>`).
 *
 * Zero platform XML dependencies (`commonMain`-safe across Android, Desktop, and iOS).
 */
class NfoMetadataProvider(
    private val loadNfoText: suspend (id: String) -> String? = { null },
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MetadataProvider {
    override val providerId: String = PROVIDER_ID

    override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> = runSuspendCatching {
        val id = query.externalId?.takeIf { it.isNotBlank() } ?: return@runSuspendCatching emptyList()
        val detail = fetchDetail(id, query.kind, query.language).getOrThrow() ?: return@runSuspendCatching emptyList()
        val meta = detail.metadata
        listOf(
            MetadataCandidate(
                canonicalKey = meta.canonicalKey,
                providerId = PROVIDER_ID,
                externalId = id,
                title = meta.title,
                originalTitle = meta.originalTitle,
                releaseDate = meta.releaseDate,
                posterUrl = meta.posterUrl,
                kind = meta.kind,
                score = 1.0f,
            ),
        )
    }

    override suspend fun fetchDetail(
        externalId: String,
        kind: WorkKind?,
        language: String,
    ): Result<MetadataFetchResult?> = runSuspendCatching {
        val raw = loadNfoText(externalId) ?: return@runSuspendCatching null
        parseNfo(raw, fallbackKey = "nfo:${externalId.trim()}", updatedAt = clockMillis()).getOrThrow()
    }

    /**
     * Parses a Kodi / Emby / Jellyfin `.nfo` XML document into [MetadataFetchResult].
     *
     * Extracts canonical keys from `<uniqueid>` / `<tmdbid>` / `<imdbid>` / `<num>` and emits
     * cross-provider [WorkKeyAlias] entries whenever multiple provider IDs are present.
     */
    fun parseNfo(
        xml: String,
        fallbackKey: String? = null,
        updatedAt: Long = clockMillis(),
    ): Result<MetadataFetchResult> = runCatching {
        val root = NfoXmlParser.parseRoot(xml)
            ?: throw IllegalArgumentException("Invalid or empty NFO XML document")

        val rootName = root.name.lowercase()
        val kind = when (rootName) {
            "movie" -> WorkKind.MOVIE
            "tvshow", "episodedetails" -> WorkKind.TV
            "musicvideo" -> WorkKind.OTHER
            else -> WorkKind.OTHER
        }

        val title = root.firstChildText("title")
            ?: root.firstChildText("originaltitle")
            ?: root.firstChildText("sorttitle")
            ?: ""
        val originalTitle = root.firstChildText("originaltitle")
            ?.takeIf { it.isNotBlank() && it != title }
        val overview = root.firstChildText("plot")
            ?: root.firstChildText("outline")
        val releaseDate = root.firstChildText("premiered")
            ?: root.firstChildText("releasedate")
            ?: root.firstChildText("aired")
            ?: root.firstChildText("year")

        val studio = root.firstChildText("studio")
            ?: root.firstChildText("maker")
            ?: root.firstChildText("label")
        val series = root.firstChild("set")?.firstChildText("name")
            ?: root.firstChildText("set")
            ?: root.firstChildText("series")

        val actors = root.childrenNamed("actor")
            .mapNotNull { it.firstChildText("name") ?: it.text.trim().takeIf(String::isNotEmpty) }
            .distinct()

        val tags = buildList {
            for (tagName in listOf("genre", "tag")) {
                for (child in root.childrenNamed(tagName)) {
                    val value = child.text.trim()
                    if (value.isNotEmpty()) add(value)
                }
            }
        }.distinct()

        val thumbs = root.childrenNamed("thumb")
        val posterUrl = thumbs.firstOrNull { it.attr("aspect").equals("poster", ignoreCase = true) }?.text?.trim()?.ifEmpty { null }
            ?: root.firstChildText("poster")
            ?: thumbs.firstOrNull { !it.attr("aspect").equals("fanart", ignoreCase = true) }?.text?.trim()?.ifEmpty { null }
        val backdropUrl = root.firstChild("fanart")?.firstChildText("thumb")
            ?: thumbs.firstOrNull { it.attr("aspect").equals("fanart", ignoreCase = true) }?.text?.trim()?.ifEmpty { null }
            ?: root.firstChildText("fanart")

        // Collect external IDs to build canonicalKey and cross-provider WorkKeyAlias entries.
        val extractedKeys = LinkedHashMap<String, String>() // normalized key -> providerId
        var defaultKey: String? = null

        for (uid in root.childrenNamed("uniqueid")) {
            val idVal = uid.text.trim()
            if (idVal.isEmpty()) continue
            val type = uid.attr("type")?.trim()?.lowercase().orEmpty()
            val mapped = mapUniqueId(type, idVal, kind)
            if (mapped != null) {
                extractedKeys[mapped.first] = mapped.second
                if (uid.attr("default").equals("true", ignoreCase = true) && defaultKey == null) {
                    defaultKey = mapped.first
                }
            }
        }
        root.firstChildText("tmdbid")?.let { idVal ->
            val mapped = mapUniqueId("tmdb", idVal, kind)
            if (mapped != null) extractedKeys.putIfAbsentCompat(mapped.first, mapped.second)
        }
        root.firstChildText("bgmid")?.let { idVal ->
            val mapped = mapUniqueId("bgm", idVal, kind)
            if (mapped != null) extractedKeys.putIfAbsentCompat(mapped.first, mapped.second)
        }
        root.firstChildText("imdbid")?.let { idVal ->
            val mapped = mapUniqueId("imdb", idVal, kind)
            if (mapped != null) extractedKeys.putIfAbsentCompat(mapped.first, mapped.second)
        }
        root.firstChildText("num")?.let { num ->
            val key = "av:${num.trim().uppercase()}"
            extractedKeys.putIfAbsentCompat(key, "nfo")
        }
        root.firstChildText("id")?.let { rawId ->
            val trimmed = rawId.trim()
            if (trimmed.isNotEmpty() && extractedKeys.isEmpty()) {
                val mapped = when {
                    trimmed.startsWith("tt", ignoreCase = true) -> mapUniqueId("imdb", trimmed, kind)
                    else -> ("nfo:$trimmed" to PROVIDER_ID)
                }
                if (mapped != null) extractedKeys.putIfAbsentCompat(mapped.first, mapped.second)
            }
        }

        val canonicalKey = defaultKey
            ?: extractedKeys.keys.firstOrNull { it.startsWith("tmdb:") }
            ?: extractedKeys.keys.firstOrNull { it.startsWith("bgm:") }
            ?: extractedKeys.keys.firstOrNull { it.startsWith("av:") }
            ?: extractedKeys.keys.firstOrNull()
            ?: fallbackKey?.takeIf { it.isNotBlank() }
            ?: "nfo:${title.ifBlank { "untitled" }}"

        val aliases = extractedKeys.entries
            .filter { (key, _) -> key != canonicalKey }
            .map { (aliasKey, prov) ->
                WorkKeyAlias(
                    aliasKey = aliasKey,
                    canonicalKey = canonicalKey,
                    providerId = prov,
                    createdAt = updatedAt,
                )
            }

        val resolvedKind = if (canonicalKey.startsWith("av:")) {
            WorkKind.AV
        } else if (canonicalKey.startsWith("bgm:")) {
            WorkKind.ANIME
        } else {
            kind
        }

        val metadata = WorkMetadata(
            canonicalKey = canonicalKey,
            title = title.ifBlank { canonicalKey },
            originalTitle = originalTitle,
            overview = overview,
            releaseDate = releaseDate,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            actors = actors,
            tags = tags,
            studio = studio,
            series = series,
            kind = resolvedKind,
            providerId = PROVIDER_ID,
            updatedAt = updatedAt,
        )

        val units = if (rootName == "episodedetails") {
            val season = root.firstChildText("season")?.toIntOrNull()
            val episode = root.firstChildText("episode")?.toIntOrNull()
            val unitKey = WorkUnit.canonicalUnitKey(season, episode)
            listOf(
                WorkUnit(
                    unitKey = unitKey,
                    workKey = canonicalKey,
                    seasonNumber = season,
                    episodeNumber = episode,
                    title = title.takeIf { it.isNotBlank() },
                    overview = overview,
                    airDate = releaseDate,
                    stillUrl = posterUrl,
                ),
            )
        } else {
            emptyList()
        }

        MetadataFetchResult(
            metadata = metadata,
            units = units,
            aliases = aliases,
        )
    }

    private fun mapUniqueId(type: String, idVal: String, kind: WorkKind): Pair<String, String>? {
        val clean = idVal.trim()
        if (clean.isEmpty()) return null
        return when (type) {
            "tmdb", "themoviedb" -> {
                val segment = if (kind == WorkKind.TV) "tv" else "movie"
                "tmdb:$segment:$clean" to "tmdb"
            }
            "bgm", "bangumi" -> "bgm:$clean" to "bangumi"
            "imdb" -> "imdb:$clean" to "imdb"
            "tvdb" -> "tvdb:$clean" to "tvdb"
            "av", "jav", "metatube" -> "av:${clean.uppercase()}" to "metatube"
            "" -> null
            else -> "$type:$clean" to type
        }
    }

    companion object {
        const val PROVIDER_ID = "nfo"
    }
}

/** Lightweight, allocation-conscious pure-Kotlin XML DOM parser for `.nfo` files. */
internal object NfoXmlParser {

    internal class XmlNode(
        val name: String,
        val attributes: Map<String, String> = emptyMap(),
        val children: MutableList<XmlNode> = mutableListOf(),
        private val textBuilder: StringBuilder = StringBuilder(),
    ) {
        val text: String get() = textBuilder.toString()

        fun appendText(value: String) {
            textBuilder.append(value)
        }

        fun attr(key: String): String? =
            attributes.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

        fun childrenNamed(tagName: String): List<XmlNode> =
            children.filter { it.name.equals(tagName, ignoreCase = true) }

        fun firstChild(tagName: String): XmlNode? =
            children.firstOrNull { it.name.equals(tagName, ignoreCase = true) }

        fun firstChildText(tagName: String): String? =
            firstChild(tagName)?.text?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun parseRoot(xml: String): XmlNode? {
        val input = xml.removePrefix("\uFEFF")
        val len = input.length
        var i = 0
        val stack = ArrayList<XmlNode>()
        var root: XmlNode? = null

        while (i < len) {
            val lt = input.indexOf('<', i)
            if (lt < 0) {
                if (stack.isNotEmpty() && i < len) {
                    stack.last().appendText(decodeEntities(input.substring(i)))
                }
                break
            }
            if (lt > i && stack.isNotEmpty()) {
                stack.last().appendText(decodeEntities(input.substring(i, lt)))
            }
            if (lt + 1 >= len) break

            when {
                // XML comment: <!-- ... -->
                input.startsWith("<!--", lt) -> {
                    val end = input.indexOf("-->", lt + 4)
                    i = if (end < 0) len else end + 3
                }
                // CDATA section: <![CDATA[ ... ]]>
                input.startsWith("<![CDATA[", lt) -> {
                    val end = input.indexOf("]]>", lt + 9)
                    val contentEnd = if (end < 0) len else end
                    if (stack.isNotEmpty()) {
                        stack.last().appendText(input.substring(lt + 9, contentEnd))
                    }
                    i = if (end < 0) len else end + 3
                }
                // Processing instruction / XML declaration: <? ... ?>
                input.startsWith("<?", lt) -> {
                    val end = input.indexOf("?>", lt + 2)
                    i = if (end < 0) len else end + 2
                }
                // DOCTYPE or other declaration: <! ... >
                input.startsWith("<!", lt) -> {
                    val end = input.indexOf('>', lt + 2)
                    i = if (end < 0) len else end + 1
                }
                // Closing tag: </name>
                input.startsWith("</", lt) -> {
                    val gt = input.indexOf('>', lt + 2)
                    if (gt < 0) break
                    val closingName = input.substring(lt + 2, gt).trim()
                    val matchIndex = stack.indexOfLast { it.name.equals(closingName, ignoreCase = true) }
                    if (matchIndex >= 0) {
                        while (stack.size > matchIndex) {
                            stack.removeAt(stack.lastIndex)
                        }
                    }
                    i = gt + 1
                }
                // Opening or self-closing tag
                else -> {
                    val gt = findTagEnd(input, lt + 1)
                    if (gt < 0) break
                    val rawTag = input.substring(lt + 1, gt).trim()
                    val selfClosing = rawTag.endsWith("/")
                    val tagBody = if (selfClosing) rawTag.dropLast(1).trim() else rawTag
                    val (tagName, attrs) = parseTagHeader(tagBody)
                    if (tagName.isNotEmpty()) {
                        val node = XmlNode(name = tagName, attributes = attrs)
                        if (stack.isEmpty()) {
                            if (root == null) root = node
                        } else {
                            stack.last().children.add(node)
                        }
                        if (!selfClosing) {
                            stack.add(node)
                        }
                    }
                    i = gt + 1
                }
            }
        }
        return root
    }

    private fun findTagEnd(input: String, start: Int): Int {
        var inQuote: Char? = null
        var i = start
        while (i < input.length) {
            val c = input[i]
            if (inQuote != null) {
                if (c == inQuote) inQuote = null
            } else {
                when (c) {
                    '"', '\'' -> inQuote = c
                    '>' -> return i
                }
            }
            i++
        }
        return -1
    }

    private fun parseTagHeader(body: String): Pair<String, Map<String, String>> {
        if (body.isEmpty()) return "" to emptyMap()
        var idx = 0
        while (idx < body.length && !body[idx].isWhitespace()) idx++
        val name = body.substring(0, idx)
        if (idx >= body.length) return name to emptyMap()

        val attrs = LinkedHashMap<String, String>()
        val len = body.length
        while (idx < len) {
            while (idx < len && body[idx].isWhitespace()) idx++
            if (idx >= len) break
            val keyStart = idx
            while (idx < len && body[idx] != '=' && !body[idx].isWhitespace()) idx++
            val key = body.substring(keyStart, idx).trim()
            while (idx < len && body[idx].isWhitespace()) idx++
            if (idx >= len || body[idx] != '=') {
                if (key.isNotEmpty()) attrs[key] = ""
                continue
            }
            idx++ // skip '='
            while (idx < len && body[idx].isWhitespace()) idx++
            if (idx >= len) break
            val quote = body[idx]
            val value = if (quote == '"' || quote == '\'') {
                idx++
                val valStart = idx
                while (idx < len && body[idx] != quote) idx++
                val v = body.substring(valStart, idx)
                if (idx < len) idx++ // skip closing quote
                decodeEntities(v)
            } else {
                val valStart = idx
                while (idx < len && !body[idx].isWhitespace()) idx++
                decodeEntities(body.substring(valStart, idx))
            }
            if (key.isNotEmpty()) attrs[key] = value
        }
        return name to attrs
    }

    internal fun decodeEntities(text: String): String {
        if ('&' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val amp = text.indexOf('&', i)
            if (amp < 0) {
                out.append(text, i, text.length)
                break
            }
            out.append(text, i, amp)
            val semi = text.indexOf(';', amp + 1)
            if (semi < 0 || semi - amp > 12) {
                out.append('&')
                i = amp + 1
                continue
            }
            val entity = text.substring(amp + 1, semi)
            val decoded = when {
                entity == "amp" -> "&"
                entity == "lt" -> "<"
                entity == "gt" -> ">"
                entity == "quot" -> "\""
                entity == "apos" -> "'"
                entity.startsWith("#x", ignoreCase = true) -> {
                    val code = entity.substring(2).toIntOrNull(16)
                    code?.let { codePointToString(it) }
                }
                entity.startsWith("#") -> {
                    val code = entity.substring(1).toIntOrNull(10)
                    code?.let { codePointToString(it) }
                }
                else -> null
            }
            if (decoded != null) {
                out.append(decoded)
                i = semi + 1
            } else {
                out.append('&')
                i = amp + 1
            }
        }
        return out.toString()
    }

    private fun codePointToString(codePoint: Int): String? {
        if (codePoint !in 0..0x10FFFF) return null
        return if (codePoint <= 0xFFFF) {
            codePoint.toChar().toString()
        } else {
            val offset = codePoint - 0x10000
            val high = (0xD800 + (offset ushr 10)).toChar()
            val low = (0xDC00 + (offset and 0x3FF)).toChar()
            charArrayOf(high, low).concatToString()
        }
    }
}
