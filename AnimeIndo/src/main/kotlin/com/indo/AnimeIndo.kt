package com.indo

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

class AnimeIndo : MainAPI() {
    override var mainUrl = "https://anime-indo.lol"
    override var name = "AnimeIndo"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA, TvType.Movie)

    // Homepage menampilkan episode terbaru
    // Struktur: <a href="/judul-episode-N/"><div class="list-anime">
    //               <img data-original="..."><p>Judul</p><span class="eps">N</span>
    //           </div></a>
    override val mainPage = mainPageOf(
        "$mainUrl/page/" to "Episode Terbaru",
        "$mainUrl/movie/page/" to "Movie"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val isMovie = request.data.contains("/movie/")

        val url = if (isMovie) {
            if (page == 1) "$mainUrl/movie/" else "$mainUrl/movie/page/$page/"
        } else {
            if (page == 1) "$mainUrl/" else "$mainUrl/page/$page/"
        }
        val document = app.get(url).document

        val home = if (isMovie) {
            // Movie page: table.otable > tr > td.vithumb (poster) + td.videsc (info)
            document.select("table.otable").mapNotNull { table ->
                val link = table.selectFirst("td.vithumb a[href]") ?: return@mapNotNull null
                val href = link.attr("href").ifBlank { null } ?: return@mapNotNull null
                val poster = link.selectFirst("img")?.attr("src")?.ifBlank { null }?.let { fixUrl(it) }
                val desc = table.selectFirst("td.videsc") ?: return@mapNotNull null
                val title = desc.selectFirst("a[href]")?.text()?.trim()?.ifBlank { null }
                    ?: return@mapNotNull null
                newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
                    this.posterUrl = poster
                }
            }.distinctBy { it.url }
        } else {
            // Episode page: div.menu a[href] > div.list-anime
            document.select("div.menu a[href]").mapNotNull { a ->
                val inner = a.selectFirst("div.list-anime") ?: return@mapNotNull null
                val href = a.attr("href").ifBlank { null } ?: return@mapNotNull null

                val title = inner.selectFirst("p")?.text()?.trim()?.ifBlank { null }
                    ?: return@mapNotNull null

                val poster = inner.selectFirst("img")?.let { img ->
                    img.attr("data-original").ifBlank { null } ?: img.attr("src").takeUnless { it.contains("loading") }
                }

                val epNum = inner.selectFirst("span.eps")?.text()?.trim()?.toIntOrNull()

                // Keep the episode URL: load() reads the anime page from its "Semua Episode" link, as
                // some episode slugs are short forms of the anime's (chii-fuyo-episode-11).
                episodeToAnimeUrl(href) to newAnimeSearchResponse(title, fixUrl(href), TvType.Anime) {
                    this.posterUrl = poster
                    addSub(epNum)
                }
            }.distinctBy { it.first }.map { it.second }
        }

        return newHomePageResponse(request.name, home)
    }

    // Convert URL episode ke URL anime
    // /jigokuraku-2nd-season-episode-10/ → /anime/jigokuraku-2nd-season/
    private fun episodeToAnimeUrl(url: String): String {
        val slug = url.trimEnd('/').substringAfterLast("/")
        val animeSlug = Regex("-episode-\\d+.*$", RegexOption.IGNORE_CASE).replace(slug, "")
        return "$mainUrl/anime/$animeSlug/"
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val document = app.get("$mainUrl/search.php?q=${URLEncoder.encode(query, "UTF-8")}").document
        val fromTables = document.select("table.otable").mapNotNull { table ->
            val link = table.selectFirst("td.videsc a[href]")
                ?: table.selectFirst("td.vithumb a[href]")
                ?: return@mapNotNull null
            val href = link.attr("href").ifBlank { null } ?: return@mapNotNull null
            val title = table.selectFirst("td.videsc a[href]")?.text()?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val poster = table.selectFirst("td.vithumb img")?.let { img ->
                img.attr("src").ifBlank { null } ?: img.attr("data-original").ifBlank { null }
            }?.let { fixUrl(it) }
            newAnimeSearchResponse(title, fixUrl(href), TvType.Anime) { this.posterUrl = poster }
        }
        if (fromTables.isNotEmpty()) return fromTables.distinctBy { it.url }

        return document.select("div.menu a[href]").mapNotNull { a ->
            val inner = a.selectFirst("div.list-anime") ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { null } ?: return@mapNotNull null
            val title = inner.selectFirst("p")?.text()?.trim()?.ifBlank { null } ?: return@mapNotNull null
            val poster = inner.selectFirst("img")?.let { img ->
                img.attr("data-original").ifBlank { null } ?: img.attr("src")
            }?.let { fixUrl(it) }
            newAnimeSearchResponse(title, fixUrl(href), TvType.Anime) { this.posterUrl = poster }
        }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        // Kalau URL episode, ambil URL anime dari link "Semua Episode" di halaman
        val isEpisode = !url.contains("/anime/")
        val episodeDoc = if (isEpisode) app.get(url).document else null

        // Dari HTML: <a href="/anime/ikoku-nikki/">Semua Episode</a>
        val animeUrl = episodeDoc?.selectFirst("div.navi a[href*=/anime/]")?.attr("href")
            ?.let { fixUrl(it) }
            ?: if (url.contains("/anime/")) url
            else episodeToAnimeUrl(url)

        val document = app.get(animeUrl).document

        val title = document.selectFirst("h1.title, h2.title, h1, h2")?.text()?.trim()
            ?.replace(Regex("\\s*Subtitle\\s*Indonesia.*", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("\\s*Sub\\s*Indo.*", RegexOption.IGNORE_CASE), "")
            ?.trim()
            ?: throw ErrorLoadingException("Title not found")

        val poster = document.selectFirst("div.detail img, td.vithumb img")
            ?.attr("src")?.ifBlank { null }?.let { fixUrl(it) }

        val description = document.selectFirst("div.detail p, p.des")?.text()?.trim()
        val genres = document.select("div.detail li a").map { it.text() }.filter { it.isNotBlank() }

        // Episode list: div.ep a — teks berisi nomor episode
        val episodes = document.select("div.ep a[href]").mapNotNull { a ->
            val href = a.attr("href").ifBlank { null } ?: return@mapNotNull null
            val epText = a.text().trim()
            val ep = epText.toIntOrNull()
                ?: Regex("(\\d+)").find(href.trimEnd('/').substringAfterLast("/"))
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
            newEpisode(fixUrl(href)) { this.name = "Episode $epText"; this.episode = ep }
        }.sortedBy { it.episode }

        val tracker = APIHolder.getTracker(listOf(title), TrackerType.getTypes(TvType.Anime), null, true)

        return newAnimeLoadResponse(title, animeUrl, TvType.Anime) {
            engName = title
            posterUrl = tracker?.image ?: poster
            backgroundPosterUrl = tracker?.cover
            addEpisodes(DubStatus.Subbed, episodes)
            plot = description
            this.tags = genres
            addMalId(tracker?.malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document

        // <a class="server" data-video="URL">B-TUBE</a>; the iframe holds the first one again.
        val servers = document.select("a.server[data-video]")
            .map { it.attr("data-video").trim() to it.text().trim() }
            .toMutableList()
        document.selectFirst("iframe#tontonin")?.attr("src")?.trim()?.let { servers.add(it to "Utama") }

        val found = AtomicInteger(0)
        val count: (ExtractorLink) -> Unit = { found.incrementAndGet(); callback(it) }

        servers.filter { it.first.isNotBlank() }.distinctBy { it.first }.amap { (src, label) ->
            runCatching {
                // /yup.php?url=<embed> only wraps another host's player.
                val url = if (src.contains("yup.php?url=")) src.substringAfter("yup.php?url=") else fixUrl(src)
                if (url.contains("xtwap.top/")) sitePlayer(url, label, count)
                else loadExtractor(url.replace("://blogger.com/", "://www.blogger.com/"), "$mainUrl/", subtitleCallback, count)
            }.onFailure { Log.d(TAG, "$label failed: $it") }
        }
        Log.d(TAG, "servers: ${servers.map { it.second }}, links: ${found.get()}")
        return found.get() > 0
    }

    /**
     * The site's own players on play.xtwap.top: btube3.php has an MP4 in a source tag, cepat2.php and
     * hls.php set up JWPlayer with an HLS master. All of them answer 403 without the site as Referer.
     */
    private suspend fun sitePlayer(url: String, label: String, callback: (ExtractorLink) -> Unit) {
        val response = app.get(url, referer = "$mainUrl/")
        val hls = Regex("\"file\"\\s*:\\s*\"([^\"]+\\.m3u8[^\"]*)\"").find(response.text)?.groupValues?.get(1)
        if (hls != null) {
            val origin = Regex("^https?://[^/]+").find(url)?.value.orEmpty()
            val master = if (hls.startsWith("/")) origin + hls else hls
            M3u8Helper.generateM3u8(name, master, "$origin/", name = "$name $label").forEach(callback)
            return
        }

        val video = response.document.selectFirst("source[src], video[src]")?.attr("src")?.takeIf { it.startsWith("http") }
        if (video == null) {
            Log.d(TAG, "$label: no video (HTTP ${response.code})")
            return
        }
        callback(newExtractorLink(name, "$name $label", video, type = ExtractorLinkType.VIDEO) {
            this.quality = when (Regex("[?&]itag=(\\d+)").find(video)?.groupValues?.get(1)) {
                "18" -> Qualities.P360.value
                "59" -> Qualities.P480.value
                "22" -> Qualities.P720.value
                "37" -> Qualities.P1080.value
                else -> Qualities.Unknown.value
            }
        })
    }

    companion object {
        private const val TAG = "AnimeIndo"
    }
}
