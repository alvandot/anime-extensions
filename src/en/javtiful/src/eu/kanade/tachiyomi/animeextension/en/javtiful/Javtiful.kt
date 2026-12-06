package eu.kanade.tachiyomi.animeextension.en.javtiful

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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

@Source
abstract class Javtiful : AniSource() {
    override val supportsLatest = true

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchListing("/videos", page, "sort" to "most_viewed")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchListing("/videos", page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage =
        if (query.isBlank()) getPopularAnime(page) else fetchListing("/search", page, "q" to query)

    private suspend fun fetchListing(path: String, page: Int, parameter: Pair<String, String>? = null): AnimesPage {
        val listingUrl = (baseUrl + path).toHttpUrl().newBuilder().apply {
            parameter?.let { (name, value) -> addQueryParameter(name, value) }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(listingUrl).use { it.asJsoup() }
        val items = document.select(".front-video-card, .video-card").mapNotNull { card ->
            if (card.hasClass("video-card--partner") || card.hasClass("front-partner-card")) return@mapNotNull null
            val link = card.selectFirst(".front-video-title[href], .video-card__title[href], a[href*=\"/video/\"]") ?: return@mapNotNull null
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (url.host != listingUrl.host || "video" !in url.pathSegments) return@mapNotNull null
            val titleLink = card.selectFirst(".front-video-title, .video-card__title")
            val name = titleLink?.text().orEmpty().ifBlank { titleLink?.attr("title").orEmpty() }
                .ifBlank { link.attr("title") }.ifBlank { url.pathSegments.last().replace('-', ' ') }
            SAnime.create().apply {
                setUrlWithoutDomain(url.toString())
                title = name
                thumbnail_url = card.selectFirst("img")?.let { image ->
                    sequenceOf("data-front-lazy-src", "data-front-lazy-current-src", "src")
                        .map(image::absUrl)
                        .firstOrNull { it.isNotBlank() && !it.endsWith(".svg") }
                }
            }
        }.distinctBy { it.url }
        val hasNext = items.isNotEmpty() && document.select("a[rel=next], .front-pagination a, .pagination a").any { link ->
            val next = link.absUrl("href").toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull()
            next != null && next > page
        }
        return AnimesPage(items, hasNext)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (fetchDetails) {
            val document = client.get(getAnimeUrl(anime)).use { it.asJsoup() }
            document.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf(String::isNotBlank)?.let { anime.title = it }
            anime.description = document.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")
            document.selectFirst("meta[property=og:image]")?.absUrl("content")?.takeIf(String::isNotBlank)?.let { anime.thumbnail_url = it }
        }
        return SAnimeUpdate(
            anime = anime,
            episodes = if (fetchEpisodes) {
                listOf(SEpisode.create().apply {
                    url = anime.url
                    name = anime.title
                    episode_number = 1F
                })
            } else {
                episodes
            },
        )
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val document = client.get(getEpisodeUrl(episode)).use { it.asJsoup() }
        val pageUrl = document.location().toHttpUrl()
        val playbackHeaders = headers.newBuilder().set("Referer", pageUrl.toString()).build()
        val sources = playerSources(document) + document.select("video[src], video source[src]").map {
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

    private fun playerSources(document: Document): List<PlayerSource> = document
        .selectFirst("script#frontWatchConfig")
        ?.data()
        ?.tryParse<PlayerConfig>()
        ?.playerSources.orEmpty()

    @Serializable
    private class PlayerConfig(val playerSources: List<PlayerSource> = emptyList())

    @Serializable
    private class PlayerSource(val src: String = "", val size: Int? = null)
}
