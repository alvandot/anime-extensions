package eu.kanade.tachiyomi.animeextension.all.xnxx

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.ParsedAnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Source
abstract class Xnxx :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun popularAnimeSelector() = ".thumb-block:has(.thumb > a[href^=/video-]):has(.thumb-under a[href^=/video-])"

    override fun popularAnimeRequest(page: Int): Request {
        val month = SimpleDateFormat("yyyy-MM", Locale.ROOT).format(Date())
        return GET("$baseUrl/best/$month/${page - 1}", headers)
    }

    override fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        val link = element.selectFirst(".thumb-under a[href^=/video-]")!!
        setUrlWithoutDomain(link.absUrl("href"))
        title = link.attr("title").ifBlank { link.text() }
        thumbnail_url = element.selectFirst(".thumb > a img")?.let { image ->
            image.absUrl("data-src").ifBlank { image.absUrl("src") }
        }
    }

    override fun popularAnimeNextPageSelector() = "div.pagination a.next[href]"

    override fun episodeListParse(response: Response): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val episode = SEpisode.create().apply {
            name = "Video"
            setUrlWithoutDomain(response.request.url.toString())
            date_upload = System.currentTimeMillis()
        }
        episodes.add(episode)
        return episodes
    }

    override fun episodeListSelector() = throw Exception("not used")

    override fun episodeFromElement(element: Element) = throw Exception("not used")

    override fun videoListParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val sourcesJson = document.select("script:containsData(html5player.setVideoUrl)").toString()
        val lowQuality = sourcesJson.substringAfter("VideoUrlLow('").substringBefore("')")
        val hlsQuality = sourcesJson.substringAfter("setVideoHLS('").substringBefore("')")
        val highQuality = sourcesJson.substringAfter("VideoUrlHigh('").substringBefore("')")
        return listOf(
            Video(videoUrl = lowQuality, videoTitle = "Low"),
            Video(videoUrl = hlsQuality, videoTitle = "HLS"),
            Video(videoUrl = highQuality, videoTitle = "High"),
        )
    }

    override fun videoListSelector() = throw Exception("not used")

    override fun videoFromElement(element: Element) = throw Exception("not used")

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "HLS")
        if (quality != null) {
            val newList = mutableListOf<Video>()
            var preferred = 0
            for (video in this) {
                if (video.videoTitle == quality) {
                    newList.add(preferred, video)
                    preferred++
                } else {
                    newList.add(video)
                }
            }
            return newList
        }
        return this
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val term = query.trim().ifEmpty {
            filters.filterIsInstance<Tags>().firstOrNull()?.state.orEmpty().trim()
        }
        if (term.isEmpty()) return popularAnimeRequest(page)

        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("search/hits")
            .addPathSegment(term)
            .addPathSegment((page - 1).toString())
            .build()
        return GET(url, headers)
    }

    override fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    override fun searchAnimeNextPageSelector(): String = popularAnimeNextPageSelector()

    override fun searchAnimeSelector(): String = popularAnimeSelector()

    override fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        anime.title = document.select("#video-content-metadata > div.clear-infobar strong").text()
        anime.author = document.select("#video-content-metadata > div.clear-infobar span a").text()
        anime.description = document.select("#video-content-metadata > p").text().replace("\n", "")
        anime.genre = document.select("#video-content-metadata > div.metadata-row.video-tags > a").joinToString { it.text() }
        anime.status = SAnime.COMPLETED
        return anime
    }

    override fun latestUpdatesNextPageSelector() = throw Exception("not used")

    override fun latestUpdatesFromElement(element: Element) = throw Exception("not used")

    override fun latestUpdatesRequest(page: Int) = throw Exception("not used")

    override fun latestUpdatesSelector() = throw Exception("not used")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Search by text does not affect the filter"),
        Tags("Tag"),
    )

    internal class Tags(name: String) : AnimeFilter.Text(name)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val videoQualityPref = ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "Preferred quality"
            entries = arrayOf("High", "Low", "HLS")
            entryValues = arrayOf("High", "Low", "HLS")
            setDefaultValue("HLS")
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }
        screen.addPreference(videoQualityPref)
    }
}
