package com.indo

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * kurakura21.net, a WordPress Muvipro (idmuvi-core) adult video site.
 *
 * Listing, search and post pages are plain HTML. A post holds the servers in player tabs; each
 * tab's iframe is fetched through admin-ajax.php (action=muvipro_player_content). Current posts
 * have three servers: kr21.click (Byse), turtle4up.top (Turbovio) and k21cdn.click (F4Stream).
 * F4Stream and Turbovio links are resolved from their JSON APIs; Byse needs the player's own
 * fingerprint / proof-of-work checks, so its embed is driven in a hidden WebView.
 */
class Kurakura21(private val appContext: Context) : MainAPI() {
    override var mainUrl = "https://kurakura21.net"
    override var name = "Kurakura21"
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(TvType.NSFW)

    private val ua = mapOf(
        "User-Agent" to KURAKURA_UA,
        "Accept-Language" to "id-ID,id;q=0.9"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/page/" to "Terbaru"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/" else "${request.data}$page/"
        val doc = app.get(url, headers = ua).document
        val items = parseCards(doc)
        Log.d(TAG, "home page $page: ${items.size} items")
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/search/$encoded/", headers = ua).document
        return parseCards(doc)
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        return doc.select("article.item-infinite, article.item").mapNotNull { card ->
            val a = card.selectFirst("h2.entry-title a[href], h2 a[href], a[rel=bookmark][href]")
                ?: return@mapNotNull null
            val href = a.attr("href").trim().ifBlank { null } ?: return@mapNotNull null
            val title = a.attr("title")
                .removePrefix("Permalink to:")
                .trim()
                .ifBlank { a.text().trim() }
                .ifBlank { null } ?: return@mapNotNull null
            val poster = card.selectFirst("img.wp-post-image, img")?.let(::listingPoster)
            newMovieSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = poster
            }
        }.distinctBy { it.url }
    }

    private fun listingPoster(img: Element): String? {
        return listOf("data-lazy-src", "data-src", "src")
            .map { img.attr(it).trim() }
            .firstOrNull { it.startsWith("http") }
    }

    private fun posterFull(src: String): String {
        return src.replace(Regex("""-\d+x\d+(\.[A-Za-z0-9]+)$"""), "$1")
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = ua).document
        val title = doc.selectFirst("h1.entry-title")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" – ")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("title")?.text()?.substringBefore(" – ")?.trim()?.ifBlank { null }
            ?: throw ErrorLoadingException("Title not found")

        val poster = doc.selectFirst("article img.wp-post-image, img.wp-post-image")
            ?.let(::listingPoster)?.let(::posterFull)
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }?.let(::posterFull)

        val tags = doc.select(
            "div.gmr-movie-data a[href*=/genre/], div.gmr-movie-data a[href*=/quality/], " +
                "div.gmr-movie-data a[href*=/country/], div.gmr-movie-data a[rel=category tag]"
        ).map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val description = doc.selectFirst("div.entry-content p")?.text()?.trim()?.ifBlank { null }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = description
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = ua).document
        val postId = doc.selectFirst("#muvipro_player_content_id, div.muvipro_player_content")
            ?.attr("data-id")?.trim().orEmpty()
        if (postId.isBlank()) {
            Log.d(TAG, "no player post id on $data")
            return loadEmbeddedIframes(doc, data, subtitleCallback, callback)
        }

        val tabs = LinkedHashMap<String, String>()
        doc.select("ul.muvipro-player-tabs li a[href^=#], ul#gmr-tab li a[href^=#]").forEach { a ->
            val id = a.attr("href").removePrefix("#").trim()
            if (id.isNotBlank()) {
                tabs.putIfAbsent(id, a.text().trim().ifBlank { id.uppercase() })
            }
        }
        if (tabs.isEmpty()) {
            (1..4).forEach { tabs["p$it"] = "SERVER $it" }
        }

        var total = 0
        for ((tab, label) in tabs) {
            val body = try {
                app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    headers = ua + mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to data,
                        "Origin" to mainUrl,
                        "Accept" to "*/*"
                    ),
                    data = mapOf(
                        "action" to "muvipro_player_content",
                        "tab" to tab,
                        "post_id" to postId
                    )
                ).text
            } catch (e: Exception) {
                Log.d(TAG, "ajax $tab failed: $e")
                ""
            }
            val srcs = parseIframes(body)
            if (srcs.isEmpty()) {
                Log.d(TAG, "$tab ($label): no iframe")
                continue
            }
            for (src in srcs) {
                Log.d(TAG, "$tab ($label): iframe on ${kurakuraHostOf(src)}")
                var got = false
                val emit: (ExtractorLink) -> Unit = { link ->
                    got = true
                    callback(link)
                }
                val ok = try {
                    resolveEmbed(src, label, data, subtitleCallback, emit)
                } catch (e: Exception) {
                    Log.d(TAG, "resolve ${kurakuraHostOf(src)} failed: $e")
                    false
                }
                if (ok || got) total++ else Log.d(TAG, "$tab ($label): no link from ${kurakuraHostOf(src)}")
            }
        }
        Log.d(TAG, "loadLinks: $total link(s)")
        return total > 0
    }

    private fun parseIframes(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val fromDoc = Jsoup.parse(html).select("iframe[src]").map { it.attr("src").trim() }
        val fromRegex = Regex("""(?i)<iframe[^>]*\bsrc\s*=\s*["']?([^"'\s>]+)""")
            .findAll(html).map { it.groupValues[1].trim() }.toList()
        return (fromDoc + fromRegex)
            .map { it.replace("&amp;", "&") }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
    }

    private suspend fun resolveEmbed(
        src: String,
        serverLabel: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val host = kurakuraHostOf(src)
        return when {
            host.contains("kr21") || host.contains("byse") ->
                kurakuraResolveByse(src, serverLabel, mainUrl, appContext, callback)
            host.contains("turtle") ->
                kurakuraResolveTurbovio(src, serverLabel, callback)
            host.contains("k21cdn") || host.contains("f4stream") ->
                kurakuraResolveF4Stream(src, serverLabel, callback)
            else -> {
                val page = runCatching { app.get(src, headers = ua).document }.getOrNull()
                val api = page?.selectFirst("[data-api]")?.attr("data-api")?.trim().orEmpty()
                if (api.startsWith("/api/play/")) {
                    kurakuraResolveF4Stream(src, serverLabel, callback, page)
                } else {
                    var count = 0
                    loadExtractor(src, referer, subtitleCallback) { link ->
                        count++
                        callback(link)
                    }
                    count > 0
                }
            }
        }
    }

    private suspend fun loadEmbeddedIframes(
        doc: Document,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val srcs = doc.select("div.gmr-server-wrap iframe[src], div.tab-content-ajax iframe[src]")
            .map { it.attr("src").trim() }
            .filter { it.startsWith("http") }
            .distinct()
        if (srcs.isEmpty()) return false
        var total = 0
        for (src in srcs) {
            var got = false
            val ok = runCatching {
                resolveEmbed(src, "Server", referer, subtitleCallback) { link ->
                    got = true
                    callback(link)
                }
            }.getOrDefault(false)
            if (ok || got) total++
        }
        return total > 0
    }

    companion object {
        private const val TAG = "Kurakura21"
    }
}
