package eu.kanade.tachiyomi.animeextension.es.hla

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.mediafireextractor.MediaFireExtractor
import aniyomi.lib.mediafireextractor.MediaFireLink
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.megaextractor.MegaLink
import aniyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import aniyomi.lib.voeextractor.VoeExtractor
import aniyomi.lib.youruploadextractor.YourUploadExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.Locale

@Source
abstract class HLa :
    AniSource(),
    ConfigurableAnimeSource {

    override val name = "H-La"
    override val baseUrl: String
        get() = String(
            Base64.decode("aGVudGFpbGEuY29t", Base64.DEFAULT),
            Charsets.UTF_8,
        ).let { "https://$it" }
    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()

    companion object {
        private const val PREF_QUALITY_KEY = "preferred-quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val QUALITY_LIST = arrayOf("1080", "720", "480", "360")

        private const val PREF_SERVER_KEY = "preferred-server"
        private const val PREF_SERVER_DEFAULT = "MediaFire"

        private val SERVER_LIST = arrayOf(
            "MediaFire",
            "Mp4Upload",
            "MEGA",
            "YourUpload",
            "VidHide",
            "Arc",
            "Voe",
        )
    }

    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val yourUploadExtractor by lazy { YourUploadExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val mediaFireExtractor by lazy {
        MediaFireExtractor(client, headers, "https://www.mediafire.com")
    }
    private val megaExtractor by lazy { MegaExtractor(client) }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val document = client.get(
            "$baseUrl/catalogo?order=popular&page=$page",
            headers,
        ).useAsJsoup()
        return parseCatalog(document)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val document = client.get(
            "$baseUrl/catalogo?order=latest_released&page=$page",
            headers,
        ).useAsJsoup()
        return parseCatalog(document)
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val params = HLaFilters.getSearchParameters(filters)
        val url = when {
            query.isNotEmpty() -> "$baseUrl/catalogo?search=$query&page=$page"
            params.filter.isNotBlank() -> "$baseUrl/catalogo?${params.getQuery().removePrefix("&")}&page=$page"
            else -> "$baseUrl/catalogo?order=popular&page=$page"
        }
        val document = client.get(url, headers).useAsJsoup()
        return parseCatalog(document)
    }

    private fun parseCatalog(document: org.jsoup.nodes.Document): AnimesPage {
        val elements = document.select("[class*=\"group/item\"]")
        val hasNext = document.select(
            ".flex span.pointer-events-none:not([class*=\"max-sm:hidden\"]) ~ a",
        ).any()
        val animes = elements.map { element ->
            SAnime.create().apply {
                setUrlWithoutDomain(element.select("a").attr("abs:href"))
                title = element.selectFirst("header > h3")!!.text()
                thumbnail_url = element.selectFirst(".bg-current img")!!.attr("abs:src")
                description = element.selectFirst(".line-clamp-6")?.text()
            }
        }
        return AnimesPage(animes, hasNext)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime = anime, episodes = episodes)
        }
        val url = if (anime.url.startsWith("http")) anime.url else "$baseUrl${anime.url}"
        val document = client.get(url, headers).useAsJsoup()
        val updatedAnime = if (fetchDetails) {
            anime.apply {
                thumbnail_url = document.selectFirst("img.aspect-poster")!!.attr("abs:src")
                title = document.selectFirst("header h1.text-lead")!!.text()
                description = document.select(".items-start > .entry > p").text()
                genre = document.select("header .items-center a.rounded-full")
                    .joinToString { it.text() }
                status = if (
                    document.select("header .text-sm span")
                        .any { it.text().contains("En emisión") }
                ) {
                    SAnime.ONGOING
                } else {
                    SAnime.COMPLETED
                }
            }
        } else {
            anime
        }
        val updatedEpisodes = if (fetchEpisodes) {
            document.select(".from-mute article[class*=\"group/item\"]")
                .reversed()
                .map { element ->
                    val href = element.select("a").attr("href")
                    val epNum = href.substringAfterLast("/")
                    SEpisode.create().apply {
                        episode_number = epNum.toFloatOrNull() ?: 0f
                        name = "Episodio $epNum"
                        setUrlWithoutDomain(href)
                    }
                }
        } else {
            episodes
        }
        return SAnimeUpdate(
            anime = updatedAnime,
            episodes = updatedEpisodes,
        )
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = if (episode.url.startsWith("http")) episode.url else "$baseUrl${episode.url}"
        val document = client.get(url, headers).useAsJsoup()
        val scriptData = document.selectFirst("script:containsData(embeds:{)")?.data()
            ?: return emptyList()
        val videoServers = scriptData.substringAfter("embeds:{").substringBefore("uses:")
        val serverUrls = fetchUrls(videoServers)

        val videos = coroutineScope {
            serverUrls.map { serverUrl ->
                async(Dispatchers.IO) {
                    val matched = conventions.firstOrNull { (_, names) ->
                        names.any { it.lowercase(Locale.ROOT) in serverUrl.lowercase(Locale.ROOT) }
                    }?.first
                    try {
                        when (matched) {
                            "voe" -> voeExtractor.videosFromUrl(serverUrl)
                            "arc" -> {
                                val arcUrl = serverUrl.substringAfter("#", "")
                                if (arcUrl.isNotBlank()) listOf(Video(videoUrl = arcUrl, videoTitle = "Arc")) else emptyList()
                            }
                            "yourupload" -> yourUploadExtractor.videoFromUrl(serverUrl, headers = headers)
                            "mp4upload" -> mp4uploadExtractor.videosFromUrl(serverUrl, headers = headers)
                            "mega", "transfer" -> megaVideos(serverUrl)
                            "vidhide" -> vidHideExtractor.videosFromUrl(serverUrl)
                            "mediafire" -> {
                                val link = mediaFireExtractor.parseLink(serverUrl) as? MediaFireLink.File
                                if (link != null) {
                                    val filename = link.filename
                                        ?: mediaFireExtractor.resolveFileName(link.quickkey, hint = null)
                                    mediaFireExtractor.videoFromFile(link.quickkey, filename, displayName = "MediaFire")
                                } else {
                                    emptyList()
                                }
                            }
                            else -> universalExtractor.videosFromUrl(serverUrl, headers)
                        }
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }.flatMap { it.await() }
        }
        return sortHLaVideos(videos).toHosterList()
    }

    private fun megaVideos(url: String): List<Video> {
        val link = megaExtractor.parseLink(url) ?: return emptyList()

        return when (link) {
            is MegaLink.File -> {
                val meta = megaExtractor.resolveSingleFile(link)

                megaExtractor.videoFromSingleFile(meta).map {
                    it.copy(videoTitle = "MEGA")
                }
            }

            is MegaLink.Folder -> {
                val files = megaExtractor.listFolder(link).filterNot { it.isFolder }

                val nodes = link.subFileHandle
                    ?.let { handle -> files.filter { it.handle == handle } }
                    .orEmpty()
                    .ifEmpty { files }

                nodes.flatMap { node ->
                    megaExtractor.videoFromNode(node, folderHandle = link.handle).map {
                        val title = if (nodes.size > 1) {
                            "MEGA - ${node.name}"
                        } else {
                            "MEGA"
                        }

                        it.copy(videoTitle = title)
                    }
                }
            }
        }
    }

    private val conventions = listOf(
        "voe" to listOf("voe", "tubelessceliolymph", "simpulumlamerop", "urochsunloath", "nathanfromsubject", "yip.", "metagnathtuggers", "donaldlineelse"),
        "arc" to listOf("arc", "dotanborito"),
        "mp4upload" to listOf("mp4upload"),
        "mega" to listOf("mega.nz", "mega.co.nz"),
        "transfer" to listOf("transfer.it"),
        "yourupload" to listOf("yourupload", "yupi"),
        "vidhide" to listOf("ahvsh", "streamhide", "guccihide", "streamvid", "vidhide", "kinoger", "smoothpre", "dhtpre", "peytonepre", "earnvids", "ryderjet", "ghbrisk"),
        "mediafire" to listOf("mediafire"),
    )

    private fun sortHLaVideos(videos: List<Video>): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
            ?: PREF_QUALITY_DEFAULT

        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
            ?: PREF_SERVER_DEFAULT

        val serverOrder = listOf(server) + SERVER_LIST.filterNot {
            it.equals(server, ignoreCase = true)
        }

        return videos.sortedWith(
            compareBy<Video> { video ->
                val index = serverOrder.indexOfFirst {
                    video.videoTitle.contains(it, ignoreCase = true)
                }
                if (index >= 0) index else serverOrder.size
            }.thenBy {
                if (it.videoTitle.contains(quality, ignoreCase = true)) 0 else 1
            }.thenByDescending {
                it.resolution ?: 0
            },
        )
    }

    private fun fetchUrls(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val linkRegex = Regex(
            """(https?://(www\.)?[-a-zA-Z0-9@:%._+~#=]{1,256}\.[a-zA-Z0-9()]{1,6}\b([-a-zA-Z0-9()@:%_+.~#?&/=]*))""",
        )
        return linkRegex.findAll(text)
            .map { it.value.trim().removeSurrounding("\"") }
            .toList()
    }

    override fun getFilterList(): AnimeFilterList {
        val genres = HLaFilters.fetchGenres(client)
        return HLaFilters.getFilterList(genres)
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = SERVER_LIST
            entryValues = SERVER_LIST
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).apply()
                true
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = QUALITY_LIST
            entryValues = QUALITY_LIST
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).apply()
                true
            }
        }.also(screen::addPreference)
    }
}
