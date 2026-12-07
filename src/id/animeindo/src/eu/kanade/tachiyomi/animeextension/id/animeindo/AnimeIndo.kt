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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class AnimeIndo : AnimeStream() {

    override val fetchFilters = false

    private val directoryUrl get() = "$baseUrl/anime-list/"
    private val popularCatalogLock = Mutex()
    private var popularCatalog: List<SAnime> = emptyList()

    override fun popularAnimeRequest(page: Int) = latestUpdatesRequest(1)

    override fun popularAnimeSelector() = ".nganan table.ztable"

    override fun popularAnimeFromElement(element: Element) = animeFromLink(
        element.selectFirst("td.zvidesc a[href]")!!,
        element.selectFirst("td.zvithumb img"),
    )

    override fun popularAnimeNextPageSelector(): String? = null

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val catalog = popularCatalogLock.withLock {
            if (page == 1 || popularCatalog.isEmpty()) {
                popularCatalog = loadPopularCatalog()
            }
            popularCatalog
        }
        val start = ((page.toLong() - 1) * POPULAR_PAGE_SIZE).coerceIn(0, catalog.size.toLong()).toInt()
        val end = (start + POPULAR_PAGE_SIZE).coerceAtMost(catalog.size)
        val results = catalog.subList(start, end).map { entry ->
            SAnime.create().apply {
                url = entry.url
                title = entry.title
                thumbnail_url = entry.thumbnail_url
            }
        }
        return AnimesPage(results, end < catalog.size)
    }

    private suspend fun loadPopularCatalog(): List<SAnime> = coroutineScope {
        val home = async { client.newCall(popularAnimeRequest(1)).awaitSuccess().useAsJsoup() }
        val directory = client.newCall(GET(directoryUrl, headers)).awaitSuccess().useAsJsoup()
            .select(DIRECTORY_SELECTOR)
            .map { animeFromLink(it, null) }
        check(directory.isNotEmpty()) { "AnimeIndo directory is empty" }

        val homepage = home.await()
        val ranked = homepage.select(popularAnimeSelector()).map(::popularAnimeFromElement)
        val canonicalUrls = directory.mapTo(hashSetOf()) { it.url }
        val recent = homepage.select(latestUpdatesSelector()).map(::latestUpdatesFromElement)
            .filter { it.url in canonicalUrls }

        // Use canonical directory links for the full catalog.
        (ranked + recent + directory).distinctBy { it.url }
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
        if (query.isBlank()) return GET(directoryUrl, headers)

        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("search.php")
            .addQueryParameter("q", query.trim())
            .build()
        return GET(url, headers)
    }

    override fun searchAnimeSelector() = "table.otable:has(td.videsc a[href]), $DIRECTORY_SELECTOR"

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
        const val POPULAR_PAGE_SIZE = 24
        const val DIRECTORY_SELECTOR = ".anime-list li a[href^=/anime/]"

        val jwPlayerFile = Regex("""["']?file["']?\s*:\s*["'](https?://[^"']+\.(?:m3u8|mp4)(?:\?[^"']*)?)["']""")
    }
}
