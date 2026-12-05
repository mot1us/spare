package io.github.mot1us.spare

/** Match a live programme to provider VOD. Channel archives and timeshift URLs are never used. */
object VodStart {
    data class Request(val query: String, val year: String = "", val season: Int? = null, val episode: Int? = null)
    fun targetLabel(request: Request): String {
        val number = when {
            request.season != null && request.episode != null -> "S${request.season.toString().padStart(2, '0')}E${request.episode.toString().padStart(2, '0')}"
            request.episode != null -> "Episode ${request.episode}"
            else -> ""
        }
        return request.query + if (number.isNotEmpty()) " · $number" else request.year.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
    }
    private val year = Regex("[\\[(]((?:19|20)[0-9]{2})[\\])]")
    private val episode = Regex("\\b(?:S([0-9]{1,3})\\s*E([0-9]{1,4})|([0-9]{1,3})x([0-9]{1,4}))\\b", RegexOption.IGNORE_CASE)
    private val prefix = Regex("^(?:(?:US|USA|UK|EN|ENG|CA|AU|Movie|Film|Cinema)\\s*[|:]\\s*)+", RegexOption.IGNORE_CASE)
    /** Version tags, including the joined "4KDV" some providers put in front of a title ("4KDV: A Film (2011)"). */
    internal val quality = Regex("\\b(?:Dolby\\s*Vision|4K\\s*-?\\s*DV|UHD\\s*-?\\s*DV|DoVi|HDR10\\+?|HDR|SDR|DV|FHD|UHD|HD|SD|4K|1080[pi]|720p|2160p|HEVC|AVC|AV1|[HX]264|[HX]265)\\b", RegexOption.IGNORE_CASE)
    /** A year after a dash at the end: "A Film - 2011". */
    private val dashYear = Regex("\\s[-–]\\s*((?:19|20)[0-9]{2})\\s*$")
    private fun clean(value: String) = quality.replace(year.replace(dashYear.replace(prefix.replace(value, ""), ""), ""), "").trim(' ', '-', ':', '|', '(', ')', '[', ']')
    private val releaseYear = Regex("(?:19|20)[0-9]{2}")
    internal fun release(item: OnDemand) = releaseYear.find(item.year)?.value ?: year.find(item.title)?.groupValues?.get(1) ?: dashYear.find(item.title)?.groupValues?.get(1).orEmpty()
    /** The name to ask a server for: no country, quality or year ("EN - 4K: A Film (2011)" → "A Film"). */
    internal fun plainName(item: OnDemand) = clean(item.title).replace(Regex("\\s{2,}"), " ").ifBlank { item.title.trim() }
    fun titleKey(item: OnDemand): String {
        val stamp = release(item)
        val value = clean(item.title)
        return ChannelSearch.key(if (stamp.isNotBlank()) value.removeSuffix(" $stamp").trimEnd(' ', '-') else value)
    }
    fun request(programme: Programme): Request? {
        val raw = programme.title.take(512)
        val numbering = episode.find(raw) ?: episode.find(programme.description.take(2048))
        val name = clean(episode.find(raw)?.let { raw.substring(0, it.range.first) } ?: raw)
        if (name.length < 2 || SportsCatalog.normalize(name) in setOf("movie", "film", "untitled", "no programme information")) return null
        val numbers = numbering?.groupValues
        return Request(name, year.find(raw)?.groupValues?.get(1).orEmpty(),
            numbers?.let { it[1].ifBlank { it[3] }.toIntOrNull() }, numbers?.let { it[2].ifBlank { it[4] }.toIntOrNull() })
    }
    fun matches(request: Request, items: List<OnDemand>) = items.filter { item ->
        item.kind in setOf("movie", "series") && titleKey(item) == ChannelSearch.key(request.query) &&
            (request.year.isBlank() || release(item).isBlank() || release(item) == request.year) && (request.episode == null || item.kind == "series")
    }
    fun choices(request: Request, items: List<OnDemand>): List<OnDemand> = matches(request, items)
        .groupBy { it.kind to release(it) }.values.mapNotNull { best(request, it) }.take(4)
    /** Remakes or movie/series collisions require a choice; quality variants of one title do not. */
    fun best(request: Request, items: List<OnDemand>): OnDemand? {
        val found = matches(request, items)
        if (found.map { it.kind }.distinct().size != 1 || found.map(::release).filter { it.isNotBlank() }.distinct().size > 1) return null
        // A provider may omit the year on one quality variant of the same title.
        val dated = found.filter { release(it) == request.year }.takeIf { request.year.isNotBlank() && it.isNotEmpty() } ?: found
        return dated.maxByOrNull { item -> when {
            Regex("\\b(4k|uhd|2160p)\\b", RegexOption.IGNORE_CASE).containsMatchIn(item.title) -> 3
            Regex("\\b(fhd|1080p)\\b", RegexOption.IGNORE_CASE).containsMatchIn(item.title) -> 2
            Regex("\\b(hd|720p)\\b", RegexOption.IGNORE_CASE).containsMatchIn(item.title) -> 1
            else -> 0
        } }
    }
}
