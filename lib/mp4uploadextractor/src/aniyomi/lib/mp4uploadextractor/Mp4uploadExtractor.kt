package aniyomi.lib.mp4uploadextractor

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.lib.jsunpacker.JsUnpacker
import okhttp3.Headers
import okhttp3.OkHttpClient

class Mp4uploadExtractor(private val client: OkHttpClient) {
    // Retain the legacy Video constructor for extensions targeting lib 14.
    @Suppress("DEPRECATION")
    fun videosFromUrl(url: String, headers: Headers, prefix: String = "", suffix: String = ""): List<Video> {
        val newHeaders = headers.newBuilder()
            .set("referer", REFERER)
            .build()

        val doc = client.newCall(GET(url, newHeaders)).execute().asJsoup()

        val script = doc.selectFirst("script:containsData(eval):containsData(p,a,c,k,e,d)")?.data()
            ?.let(JsUnpacker::unpackAndCombine)
            ?: doc.selectFirst("script:containsData(player.src)")?.data()

        if (script == null) {
            // The embed now ships the stream directly in the <video> tag instead of a script.
            val directUrl = doc.selectFirst("video[src]")?.attr("src")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("video source[src]")?.attr("src")?.takeIf { it.isNotBlank() }
                ?: return emptyList()
            return listOf(Video(videoUrl = directUrl, videoTitle = "${prefix}Mp4Upload$suffix", headers = newHeaders))
        }

        val videoUrl = script.substringAfter(".src(").substringBefore(")")
            .substringAfter("src:").substringAfter('"').substringBefore('"')

        val resolution = QUALITY_REGEX.find(script)?.groupValues?.let { "${it[1]}p" } ?: "Unknown resolution"
        val quality = "${prefix}Mp4Upload - $resolution$suffix"

        return listOf(Video(videoUrl = videoUrl, videoTitle = quality, headers = newHeaders))
    }

    companion object {
        private val QUALITY_REGEX by lazy { """\WHEIGHT=(\d+)""".toRegex() }
        private const val REFERER = "https://mp4upload.com/"
    }
}
