package eu.kanade.tachiyomi.animeextension.id.animeindo

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeIndo : AnimeStream() {

    override val fetchFilters = false

    override fun popularAnimeRequest(page: Int) = latestUpdatesRequest(page)

    override fun popularAnimeSelector() = ".nganan table.ztable"

    override fun popularAnimeFromElement(element: Element) = animeFromLink(
        element.selectFirst("td.zvidesc a[href]")!!,
        element.selectFirst("td.zvithumb img"),
    )

    override fun popularAnimeNextPageSelector() = latestUpdatesNextPageSelector()

    override fun popularAnimeParse(response: Response): AnimesPage {
        val isFirstPage = response.request.url.encodedPath == "/"
        val document = response.useAsJsoup()
        val ranked = document.select(popularAnimeSelector()).map(::popularAnimeFromElement)
        val recent = document.select(latestUpdatesSelector()).map(::latestUpdatesFromElement)
        val rankedUrls = ranked.mapTo(hashSetOf()) { it.url }

        // The site ranks only the titles in the sidebar. Fill the rest with recent series.
        val anime = ranked.takeIf { isFirstPage }.orEmpty() +
            recent.filterNot { it.url in rankedUrls }.distinctBy { it.url }
        val hasNextPage = document.selectFirst(popularAnimeNextPageSelector()) != null
        return AnimesPage(anime, hasNextPage)
    }

    override fun latestUpdatesRequest(page: Int) = GET(
        if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/",
        headers,
    )

    override fun latestUpdatesSelector() = ".ngiri a[href^=/]:not([href^=//]):has(.list-anime)"

    override fun latestUpdatesFromElement(element: Element) = SAnime.create().apply {
        val slug = element.absUrl("href").toHttpUrl().encodedPath.trim('/')
            .substringBeforeLast("-episode-")
        setUrlWithoutDomain("/anime/$slug/")
        title = element.selectFirst(".list-anime p")!!.text()
        thumbnail_url = element.selectFirst("img")?.let {
            it.absUrl("data-original").ifEmpty { it.getImageUrl() }
        }
    }

    override fun latestUpdatesNextPageSelector() = ".ngiri .pag a:matchesOwn(^»$)"

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isBlank()) return GET("$baseUrl/anime-list/", headers)

        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("search.php")
            .addQueryParameter("q", query.trim())
            .build()
        return GET(url, headers)
    }

    override fun searchAnimeSelector() = "table.otable:has(td.videsc a[href]), .anime-list li a[href]"

    override fun searchAnimeFromElement(element: Element) = if (element.tagName() == "a") {
        animeFromLink(element, null)
    } else {
        animeFromLink(
            element.selectFirst("td.videsc a[href]")!!,
            element.selectFirst("td.vithumb img"),
        )
    }

    override fun searchAnimeNextPageSelector(): String? = null

    private fun animeFromLink(link: Element, image: Element?) = SAnime.create().apply {
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.text()
        thumbnail_url = image?.getImageUrl()
    }

    override fun animeDetailsParse(document: Document) = SAnime.create().apply {
        setUrlWithoutDomain(document.location())
        val details = document.selectFirst(".ngirix .detail")
        title = document.selectFirst("h1.title")!!.text()
        thumbnail_url = details?.selectFirst("img")?.getImageUrl()
        genre = details?.select("a[rel=tag]")?.eachText()?.joinToString()
        description = details?.select("p")?.eachText()?.joinToString("\n\n")
    }

    override fun episodeListSelector() = ".ngirix .ep a[href]"

    override fun episodeListParse(response: Response): List<SEpisode> = super.episodeListParse(response).asReversed()

    override fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val number = element.text()
        name = "Episode $number"
        episode_number = number.toFloatOrNull() ?: -1F
    }

    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()
        val servers = document.select(".servers a[data-video]")
            .ifEmpty { document.select("iframe#tontonin[src]") }

        return servers.parallelCatchingFlatMapBlocking { server ->
            val embedUrl = server.absUrl(if (server.hasAttr("data-video")) "data-video" else "src")
                .takeIf(String::isNotBlank) ?: return@parallelCatchingFlatMapBlocking emptyList()
            val embedHeaders = headers.newBuilder().set("Referer", document.location()).build()
            val player = client.newCall(GET(embedUrl, embedHeaders)).awaitSuccess().useAsJsoup()
            val origin = player.location().toHttpUrl().newBuilder()
                .encodedPath("/")
                .query(null)
                .fragment(null)
                .build()
            val mediaHeaders = headers.newBuilder().set("Referer", origin.toString()).build()

            val sources = player.select("video source[src], video[src]").map { it.absUrl("src") }
            val playlistUrls = player.select("script").flatMap { script ->
                jwPlayerFile.findAll(script.data()).map { it.groupValues[1] }.toList()
            }
            val name = server.text().ifEmpty { "AnimeIndo" }

            (sources + playlistUrls).filter(String::isNotBlank).distinct().map { url ->
                Video(url, name, url, mediaHeaders)
            }
        }.sortedByDescending { ".m3u8" in it.videoUrl }
    }

    private companion object {
        val jwPlayerFile = Regex("""["']?file["']?\s*:\s*["'](https?://[^"']+\.(?:m3u8|mp4)(?:\?[^"']*)?)["']""")
    }
}
