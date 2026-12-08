package eu.kanade.tachiyomi.animeextension.en.javtiful

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class Javtiful : AniSource() {
    override val supportsLatest = true

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchListing("/videos", page, "sort" to "most_viewed")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchListing("/videos", page)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        BrowseFilter(),
        ArtistSortFilter(),
        AnimeFilter.Header("Video filters"),
        SortFilter(),
        AnimeFilter.Header("Most viewed sorts each search results page."),
        VideoTypeFilter(),
        AnimeFilter.Header("Enter a search term to filter by category."),
        CategoryFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (filters.filterIsInstance<BrowseFilter>().firstOrNull()?.showsArtists == true) {
            val sort = filters.filterIsInstance<ArtistSortFilter>().firstOrNull()?.selected ?: ArtistSort.MOST_VIEWED
            return fetchArtists(page, query.trim(), sort)
        }

        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.selected ?: SortOption.MOST_VIEWED
        val videoType = filters.filterIsInstance<VideoTypeFilter>().firstOrNull()?.selected ?: VideoType.ALL
        val categories = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.state.orEmpty().filter { it.state }
        if (query.isBlank()) {
            require(categories.isEmpty()) { "Enter a search term to filter by category." }
            return if (sort.catalogValue.isEmpty()) {
                fetchListing(videoType.path, page)
            } else {
                fetchListing(videoType.path, page, "sort" to sort.catalogValue)
            }
        }

        val parameters = buildList {
            add("q" to query.trim())
            add("sort" to sort.searchValue)
            videoType.searchValue?.let { add("video_type" to it) }
            categories.forEach { add("categories[]" to it.id) }
        }
        return fetchListing(
            "/search",
            page,
            *parameters.toTypedArray(),
            sortByViews = sort == SortOption.MOST_VIEWED,
        )
    }

    private suspend fun fetchListing(
        path: String,
        page: Int,
        vararg parameters: Pair<String, String>,
        sortByViews: Boolean = false,
    ): AnimesPage {
        val listingUrl = (baseUrl + path).toHttpUrl().newBuilder().apply {
            parameters.forEach { (name, value) -> addQueryParameter(name, value) }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return parseVideos(client.get(listingUrl).use { it.asJsoup() }, listingUrl.host, page, sortByViews = sortByViews)
    }

    private fun parseVideos(
        document: Document,
        host: String,
        page: Int,
        previews: MutableMap<String, String>? = null,
        sortByViews: Boolean = false,
    ): AnimesPage {
        val items = document.select(".front-video-card, .video-card").mapNotNull { card ->
            if (card.hasClass("video-card--partner") || card.hasClass("front-partner-card")) return@mapNotNull null
            val link = card.selectFirst(".front-video-title[href], .video-card__title[href], a[href*=\"/video/\"]") ?: return@mapNotNull null
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (url.host != host || "video" !in url.pathSegments) return@mapNotNull null
            val titleLink = card.selectFirst(".front-video-title, .video-card__title")
            val name = titleLink?.text().orEmpty().ifBlank { titleLink?.attr("title").orEmpty() }
                .ifBlank { link.attr("title") }.ifBlank { url.pathSegments.last().replace('-', ' ') }
            val anime = SAnime.create().apply {
                setUrlWithoutDomain(url.toString())
                title = name
                card.selectFirst("[data-front-video-preview-src]")
                    ?.absUrl("data-front-video-preview-src")
                    ?.takeIf { it.startsWith("https://") }
                    ?.let { previews?.putIfAbsent(this.url, it) }
                thumbnail_url = card.selectFirst("img")?.let { image ->
                    sequenceOf("data-front-lazy-src", "data-front-lazy-current-src", "src")
                        .map(image::absUrl)
                        .firstOrNull { it.isNotBlank() && !it.endsWith(".svg") }
                }
            }
            val views = if (sortByViews) parseViewCount(card.selectFirst(".video-card__meta")?.text()) else -1L
            anime to views
        }.distinctBy { it.first.url }
        val ordered = if (sortByViews) items.sortedByDescending { it.second } else items
        return AnimesPage(ordered.map { it.first }, ordered.isNotEmpty() && hasNextPage(document, page))
    }

    private fun parseViewCount(text: String?): Long {
        val match = text?.let(VIEW_COUNT::find) ?: return -1L
        val count = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return -1L
        val multiplier = when (match.groupValues[2].uppercase()) {
            "K" -> 1_000
            "M" -> 1_000_000
            "B" -> 1_000_000_000
            else -> 1
        }
        return (count * multiplier).toLong()
    }

    private fun hasNextPage(document: Document, page: Int): Boolean = document.select("a[rel=next], .front-pagination a, .pagination a").any { link ->
        val next = link.absUrl("href").toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull()
        next != null && next > page
    }

    private suspend fun fetchArtists(page: Int, query: String, sort: ArtistSort): AnimesPage {
        val directory = (baseUrl + "/actresses").toHttpUrl().newBuilder().apply {
            if (query.isNotEmpty()) addQueryParameter("q", query)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(directory).use { it.asJsoup() }
        val artists = document.select(".directory-card--actress").mapNotNull { card ->
            val profile = card.selectFirst("a.directory-card__link[href]")?.absUrl("href")?.toHttpUrlOrNull()
                ?: return@mapNotNull null
            if (profile.host != directory.host || "actress" !in profile.pathSegments) return@mapNotNull null
            val artistName = card.selectFirst(".directory-card__name")?.text()?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            SAnime.create().apply {
                title = artistName
                setUrlWithoutDomain(
                    profile.newBuilder().apply {
                        sort.value?.let { setQueryParameter("sort", it) }
                    }.build().toString(),
                )
                thumbnail_url = card.selectFirst("img[src]")?.absUrl("src")
                description = card.selectFirst(".directory-card__count")?.text()
            }
        }.distinctBy { it.url }
        return AnimesPage(artists, artists.isNotEmpty() && hasNextPage(document, page))
    }

    private suspend fun fetchArtistUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val profile = getAnimeUrl(anime).toHttpUrl()
        val document = client.get(profile).use { it.asJsoup() }
        if (fetchDetails) {
            document.selectFirst(".profile-summary__copy h2")?.text()?.takeIf(String::isNotBlank)?.let { anime.title = it }
            document.selectFirst("meta[property=og:image]")?.absUrl("content")?.takeIf(String::isNotBlank)?.let { anime.thumbnail_url = it }
        }
        if (!fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val videos = linkedMapOf<String, SAnime>()
        val previews = mutableMapOf<String, String>()
        var page = 1
        var listing = parseVideos(document, profile.host, page, previews)
        while (true) {
            val priorCount = videos.size
            listing.animes.forEach { videos.putIfAbsent(it.url, it) }
            if (!listing.hasNextPage || videos.size == priorCount) break
            val next = profile.newBuilder().setQueryParameter("page", (++page).toString()).build()
            listing = parseVideos(client.get(next).use { it.asJsoup() }, profile.host, page, previews)
        }
        return SAnimeUpdate(
            anime,
            videos.values.mapIndexed { index, video ->
                SEpisode.create().apply {
                    url = video.url
                    name = video.title
                    preview_url = video.thumbnail_url
                    previews[video.url]?.let { preview ->
                        setEpisodeMemo?.invoke(this, JsonObject(mapOf("javtiful.preview" to JsonPrimitive(preview))))
                    }
                    episode_number = (videos.size - index).toFloat()
                }
            },
        )
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (getAnimeUrl(anime).toHttpUrlOrNull()?.pathSegments?.dropLast(1)?.lastOrNull() == "actress") {
            return fetchArtistUpdate(anime, episodes, fetchDetails, fetchEpisodes)
        }
        if (fetchDetails) {
            val document = client.get(getAnimeUrl(anime)).use { it.asJsoup() }
            document.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf(String::isNotBlank)?.let { anime.title = it }
            anime.description = document.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")
            document.selectFirst("meta[property=og:image]")?.absUrl("content")?.takeIf(String::isNotBlank)?.let { anime.thumbnail_url = it }
        }
        return SAnimeUpdate(
            anime = anime,
            episodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        url = anime.url
                        name = anime.title
                        preview_url = anime.thumbnail_url
                        episode_number = 1F
                    },
                )
            } else {
                episodes
            },
        )
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode), cacheControl = CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val pageUrl = document.location().toHttpUrl()
        val playbackHeaders = headers.newBuilder()
            .set("Origin", pageUrl.resolve("/")!!.toString().removeSuffix("/"))
            .set("Referer", pageUrl.toString())
            .build()
        val sources = playbackSources(document, pageUrl, playbackHeaders).ifEmpty { playerSources(document) } + document.select("video[src], video source[src]").map {
            PlayerSource(it.attr("src"), it.attr("size").toIntOrNull())
        }
        return sources.mapNotNull { source ->
            val rawUrl = source.src.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val url = pageUrl.resolve(rawUrl) ?: return@mapNotNull null
            val resolution = source.size?.takeIf { it > 0 }
            Video(
                videoUrl = url.toString(),
                videoTitle = resolution?.let { it.toString() + "p" } ?: "Javtiful",
                resolution = resolution,
                headers = playbackHeaders,
                initialized = true,
            )
        }.distinctBy { it.videoUrl }.toHosterList()
    }

    private suspend fun playbackSources(
        document: Document,
        pageUrl: HttpUrl,
        playbackHeaders: Headers,
    ): List<PlayerSource> {
        val rawConfig = document.selectFirst("script#watch-config")?.data() ?: return emptyList()
        val playback = rawConfig.parseAs<WatchConfig>().playback ?: return emptyList()
        val endpoint = pageUrl.resolve(playback.endpoint)
            ?.takeIf { it.scheme == pageUrl.scheme && it.host == pageUrl.host && it.port == pageUrl.port }
            ?: return emptyList()
        val requestHeaders = playbackHeaders.newBuilder()
            .set("Accept", "application/json")
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val result = client.post(endpoint, requestHeaders, playback.form()).parseAs<PlaybackResponse>()
        check(result.success) { result.message.ifBlank { "Javtiful could not load this video" } }

        val probeHeaders = playbackHeaders.newBuilder().set("Range", "bytes=0-0").build()
        return result.sources.map { source ->
            val retryOrigin = source.retryCdnOrigin.toHttpUrlOrNull()
            val url = pageUrl.resolve(source.src)
            val token = url?.takeIf { it.host == pageUrl.host }?.encodedPath
                ?.let { MEDIA_TOKEN.matchEntire(it)?.groupValues?.get(1) }
            if (url == null || source.wafAliasRetry.isBlank() || retryOrigin == null || retryOrigin.scheme != "https" || token == null) {
                return@map source
            }
            val status = client.get(url, probeHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.code }
            if (status != 403) return@map source

            val retry = client.post(endpoint, requestHeaders, playback.form(token), ensureSuccess = false).use {
                if (it.isSuccessful) it.parseAs<PlaybackResponse>() else null
            }
            val replacement = retry?.retrySrc?.toHttpUrlOrNull()?.takeIf {
                retry.success && it.scheme == retryOrigin.scheme && it.host == retryOrigin.host &&
                    it.port == retryOrigin.port && it.encodedPath.startsWith("/v/")
            } ?: return@map source
            source.copy(src = replacement.toString())
        }
    }

    @Serializable
    private class WatchConfig(val playback: PlaybackRequest? = null)

    @Serializable
    private class PlaybackRequest(val endpoint: String, val ticket: String = "") {
        fun form(failedMedia: String? = null): FormBody = FormBody.Builder().apply {
            if (ticket.isNotEmpty()) add("ticket", ticket)
            failedMedia?.let { add("failedMedia", it) }
        }.build()
    }

    @Serializable
    private class PlaybackResponse(
        val success: Boolean = false,
        val sources: List<PlayerSource> = emptyList(),
        val message: String = "",
        val retrySrc: String = "",
    )

    private fun playerSources(document: Document): List<PlayerSource> {
        val config = document.selectFirst("script#frontWatchConfig")?.data() ?: return emptyList()
        return try {
            config.parseAs<PlayerConfig>().playerSources
        } catch (_: SerializationException) {
            emptyList()
        }
    }

    @Serializable
    private class PlayerConfig(val playerSources: List<PlayerSource> = emptyList())

    @Serializable
    private data class PlayerSource(
        val src: String = "",
        val size: Int? = null,
        val wafAliasRetry: String = "",
        val retryCdnOrigin: String = "",
    )

    private class BrowseFilter : AnimeFilter.Select<String>("Browse", arrayOf("Videos", "Artists")) {
        val showsArtists: Boolean get() = state == 1
    }

    private enum class ArtistSort(val label: String, val value: String?) {
        MOST_VIEWED("Most viewed", "popular"),
        LATEST("Latest", null),
        TODAY("Added today", "added_today"),
        WEEK("Added this week", "added_week"),
        MONTH("Added this month", "added_month"),
    }

    private class ArtistSortFilter : AnimeFilter.Select<String>("Sort artist videos by", ArtistSort.entries.map { it.label }.toTypedArray()) {
        val selected: ArtistSort get() = ArtistSort.entries[state]
    }

    private enum class SortOption(val label: String, val searchValue: String, val catalogValue: String) {
        RELEVANT("Default", "relevant", "most_viewed"),
        LATEST("Latest", "latest", ""),
        MOST_VIEWED("Most viewed", "popular", "most_viewed"),
    }

    private class SortFilter : AnimeFilter.Select<String>("Sort by", SortOption.entries.map { it.label }.toTypedArray(), SortOption.MOST_VIEWED.ordinal) {
        val selected: SortOption get() = SortOption.entries[state]
    }

    private enum class VideoType(val label: String, val searchValue: String?, val path: String) {
        ALL("All", null, "/videos"),
        CENSORED("Censored", "censored", "/censored"),
        UNCENSORED("Uncensored", "uncensored", "/uncensored"),
        REDUCING_MOSAIC("Reducing Mosaic", "reducing_mosaic", "/reducing-mosaic"),
    }

    private class VideoTypeFilter : AnimeFilter.Select<String>("Video type", VideoType.entries.map { it.label }.toTypedArray()) {
        val selected: VideoType get() = VideoType.entries[state]
    }

    private class Category(label: String, val id: String) : AnimeFilter.CheckBox(label)

    private class CategoryFilter :
        AnimeFilter.Group<Category>(
            "Categories",
            listOf(
                Category("Big Tits", "3"),
                Category("Beautiful Girl", "26"),
                Category("Married Woman", "23"),
                Category("Amateur", "34"),
                Category("Mature Woman", "226"),
                Category("School Girls", "30"),
                Category("Drama", "24"),
                Category("Affair", "4"),
                Category("Office Lady", "29"),
                Category("Female Student", "31"),
                Category("Cosplay", "225"),
                Category("Female Teacher", "21"),
                Category("Chinese AV", "230"),
                Category("BBW", "25"),
                Category("Nurse", "32"),
                Category("Milf", "22"),
                Category("Female Boss", "229"),
                Category("Sister-in-law", "28"),
                Category("Female Investigator", "231"),
                Category("Hypnosis", "27"),
                Category("Housekeeper", "33"),
            ),
        )

    private companion object {
        // Aniyomi exposes episode memo metadata, while other lib 16 hosts may omit it.
        val setEpisodeMemo by lazy {
            SEpisode::class.java.methods.firstOrNull {
                it.name == "setMemo" && it.parameterTypes.contentEquals(arrayOf(JsonObject::class.java))
            }
        }
        val VIEW_COUNT = Regex("""^([\d,.]+)\s*([KMB]?)\s+views?\b""", RegexOption.IGNORE_CASE)
        val MEDIA_TOKEN = Regex("/playback/token=([0-9a-f]+)")
    }
}
