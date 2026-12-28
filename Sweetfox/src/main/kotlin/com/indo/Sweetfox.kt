package com.indo

import android.content.Context
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.metaproviders.TmdbLink
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * sweetfox.st. The catalog (home, search, details, seasons and episodes) comes from TMDB through
 * CloudStream's TmdbProvider; SweetFox itself works on TMDB ids.
 *
 * Its VidQueen player keeps several sources inside its frame. The one that needs no browser
 * challenge (Darkmatter / Jennifer) is a plain JSON file on punkflix.net:
 * /movie/<tmdb>.json or /tv/<tmdb>/<season>/<episode>.json. It carries the HLS master, quality,
 * and subtitle files. punkflix answers only when the player is sent as Referer, and its media and
 * subtitle hosts also need a browser User-Agent with that Origin/Referer. punkflix rate-limits
 * bursts with HTTP 429 (30 minutes) and does not carry every title, so when it fails loadLinks
 * opens SweetFox's backup embed players (Vidora, VidUp, VidLink) in a hidden WebView and takes the
 * first playlist they request. Their CDNs accept the manifest, segments and keys only with the
 * embed site as Referer, so that header travels on the link.
 *
 * Flikhub's Cinezo sources (proxy1.flikhub.net ...&sources=<name>) are the last resort; those
 * streams go through the proxy and need the Cinezo player's Origin/Referer as well.
 *
 * Subtitles from the punkflix source are used when present; otherwise they come from the
 * OpenSubtitles Stremio addon by IMDb id, like the other TMDB plugins here.
 */
class Sweetfox(private val appContext: Context) : TmdbProvider() {
    override var name = "Sweetfox"
    override var mainUrl = "https://sweetfox.st"
    override var lang = "en"
    override val hasMainPage = true
    override val useMetaLoadResponse = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private class Stream(val url: String, val quality: Int, val subtitles: List<Pair<String, String>> = emptyList())

    private class FlikhubStream(val label: String, val url: String, val quality: Int)

    private class Caught(val url: String)

    private class EmbedStream(val name: String, val url: String, val referer: String)

    private class Embed(val name: String, val host: String, val query: String) {
        val referer = "https://$host/"
        fun pageUrl(id: Int, season: Int?, episode: Int?): String =
            if (season != null && episode != null) {
                "https://$host/tv/$id/$season/$episode?$query"
            } else {
                "https://$host/movie/$id?$query"
            }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val link = tryParseJson<TmdbLink>(data) ?: return false
        val id = link.tmdbID ?: return false
        val season = link.season
        val episode = link.episode

        val primary = try {
            fetchPunkflix(id, season, episode)
        } catch (e: Exception) {
            Log.d(TAG, "punkflix failed: $e")
            null
        }

        if (primary != null) {
            callback(
                newExtractorLink(name, "$name HLS", primary.url, type = linkType(primary.url)) {
                    this.referer = PLAYER_REFERER
                    this.headers = playerHeaders().toMutableMap()
                    this.quality = primary.quality
                }
            )
            emitSubtitles(primary.subtitles, subtitleCallback)
            if (primary.subtitles.isEmpty()) addSubtitles(link, subtitleCallback)
            Log.d(TAG, "links: 1 (punkflix)")
            return true
        }

        val embed = try {
            catchEmbedStream(id, season, episode)
        } catch (e: Exception) {
            Log.d(TAG, "embed fallback failed: $e")
            null
        }
        if (embed != null) {
            val type = if (embed.url.substringBefore("?").endsWith(".mpd", true)) {
                ExtractorLinkType.DASH
            } else {
                ExtractorLinkType.M3U8
            }
            callback(
                newExtractorLink(name, "$name ${embed.name}", embed.url, type = type) {
                    this.referer = embed.referer
                    this.headers = mutableMapOf(
                        "User-Agent" to BROWSER_UA,
                        "Referer" to embed.referer,
                    )
                    this.quality = Qualities.Unknown.value
                }
            )
            addSubtitles(link, subtitleCallback)
            Log.d(TAG, "links: 1 (${embed.name})")
            return true
        }

        val fallback = try {
            fetchFlikhub(id, season, episode)
        } catch (e: Exception) {
            Log.d(TAG, "flikhub failed: $e")
            emptyList()
        }
        fallback.forEach { stream ->
            callback(
                newExtractorLink(name, "$name ${stream.label}", stream.url, type = ExtractorLinkType.M3U8) {
                    this.referer = FLIKHUB_REFERER
                    this.headers = flikhubHeaders().toMutableMap()
                    this.quality = stream.quality
                }
            )
        }
        if (fallback.isNotEmpty()) addSubtitles(link, subtitleCallback)
        Log.d(TAG, "links: ${fallback.size} (flikhub)")
        return fallback.isNotEmpty()
    }

    private suspend fun fetchPunkflix(id: Int, season: Int?, episode: Int?): Stream? {
        val path = if (season != null && episode != null) "tv/$id/$season/$episode" else "movie/$id"
        val response = app.get("$PUNKFLIX/$path.json", headers = playerHeaders())
        if (!response.isSuccessful) {
            Log.d(TAG, "punkflix $path: HTTP ${response.code}")
            return null
        }
        val root = runCatching { JSONObject(response.text) }.getOrNull() ?: return null
        val stream = root.optJSONObject("stream") ?: return null
        val url = stream.httpUrl("hls") ?: stream.httpUrl("original") ?: stream.httpUrl("remux") ?: return null
        val quality = qualityOfResolution(root.optJSONObject("quality")?.trimmedString("resolution"))
        val subtitles = mutableListOf<Pair<String, String>>()
        val arr = root.optJSONArray("subtitles")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val sub = arr.optJSONObject(i) ?: continue
                val subUrl = sub.httpUrl("url") ?: continue
                val label = sub.trimmedString("title") ?: languageName(sub.trimmedString("language").orEmpty())
                if (subtitles.none { it.second == subUrl }) subtitles += label to subUrl
            }
        }
        return Stream(url, quality, subtitles)
    }

    /** Opens SweetFox's backup embed players one by one and takes the first manifest they load. */
    private suspend fun catchEmbedStream(id: Int, season: Int?, episode: Int?): EmbedStream? {
        for (embed in EMBEDS) {
            val pageUrl = embed.pageUrl(id, season, episode)
            val caught = try {
                catchManifest(pageUrl, embed.name, embed.host)
            } catch (e: Exception) {
                Log.d(TAG, "${embed.name} webview failed: $e")
                null
            }
            if (caught != null) {
                Log.d(TAG, "${embed.name} stream: ${caught.url.substringAfter("://").take(70)}")
                return EmbedStream(embed.name, caught.url, embed.referer)
            }
        }
        return null
    }

    private suspend fun catchManifest(pageUrl: String, name: String, host: String): Caught? {
        val found = CompletableDeferred<Caught>()
        var webView: WebView? = null
        var consoleErrors = 0
        Log.d(TAG, "$name webview start: $pageUrl")
        withContext(Dispatchers.Main) {
            val view = WebView(appContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString = BROWSER_UA
                alpha = 0f
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                        if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR && consoleErrors++ < 8) {
                            Log.d(TAG, "$name console: ${message.message().take(120)}")
                        }
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val h = request.url.host.orEmpty()
                        val keep = h == host || h.endsWith(".$host") ||
                            h == "challenges.cloudflare.com" || h.endsWith(".challenges.cloudflare.com")
                        if (!keep) Log.d(TAG, "$name navigation blocked: $h")
                        return !keep
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        Log.d(TAG, "$name page finished: ${url.take(70)} title=${view.title.orEmpty().take(40)}")
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) {
                            Log.d(TAG, "$name load error: ${error.errorCode} ${error.description}")
                        }
                    }

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        if (!found.isCompleted && MANIFEST_URL.containsMatchIn(url)) {
                            found.complete(Caught(url))
                        }
                        return null
                    }
                }
            }
            webView = view
            // Attach transparently so the player has a real viewport and autoplays like in a browser.
            runCatching {
                CommonActivity.activity?.addContentView(
                    view,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
            }.onFailure { Log.d(TAG, "$name attach failed: $it") }
            view.loadUrl(pageUrl)
        }
        val caught = try {
            withTimeoutOrNull(EMBED_TIMEOUT_MS) { found.await() }.also { result ->
                if (result == null) {
                    val state = withContext(Dispatchers.Main) {
                        val deferred = CompletableDeferred<String>()
                        val current = webView
                        if (current == null) {
                            deferred.complete("closed")
                        } else {
                            current.evaluateJavascript(STATE_JS) { raw -> deferred.complete(raw) }
                        }
                        withTimeoutOrNull(1000) { deferred.await() } ?: ""
                    }
                    Log.d(TAG, "$name timeout, page state: ${state.take(140)}")
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view -> (view.parent as? ViewGroup)?.removeView(view) }
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }
        return caught
    }

    /** Asks Flikhub's proxy-backed sources in parallel, keeping only playlists that answer. */
    private suspend fun fetchFlikhub(id: Int, season: Int?, episode: Int?): List<FlikhubStream> = coroutineScope {
        val query = if (season != null && episode != null) {
            "tv?id=$id&season=$season&episode=$episode"
        } else {
            "movie?id=$id"
        }
        FALLBACK_SOURCES.map { source ->
            async {
                try {
                    val response = app.get(
                        "$FLIKHUB/$query&mode=json&sources=$source&hevc=1",
                        headers = flikhubHeaders()
                    )
                    if (!response.isSuccessful) {
                        Log.d(TAG, "flikhub $source: HTTP ${response.code}")
                        return@async null
                    }
                    val src = runCatching { JSONObject(response.text).optJSONObject("source") }.getOrNull()
                        ?: return@async null
                    val url = src.httpUrl("url") ?: return@async null
                    val type = src.trimmedString("type")?.lowercase().orEmpty()
                    if (type != "hls" && !url.substringBefore("?").endsWith(".m3u8")) return@async null
                    if (!isPlaylist(url, flikhubHeaders())) {
                        Log.d(TAG, "flikhub $source: playlist not playable")
                        return@async null
                    }
                    val label = src.trimmedString("label") ?: source.replaceFirstChar { it.uppercase() }
                    FlikhubStream(label, url, flikhubQuality(src))
                } catch (e: Exception) {
                    Log.d(TAG, "flikhub $source failed: $e")
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun isPlaylist(url: String, headers: Map<String, String>): Boolean {
        return try {
            val http = app.get(url, headers = headers + ("Range" to "bytes=0-2047")).okhttpResponse
            if (!http.isSuccessful) {
                Log.d(TAG, "playlist probe HTTP ${http.code}")
                http.close()
                return false
            }
            http.use { it.peekBody(16).string().trimStart().startsWith("#EXTM3U") }
        } catch (e: Exception) {
            Log.d(TAG, "playlist probe failed: $e")
            false
        }
    }

    private suspend fun emitSubtitles(subtitles: List<Pair<String, String>>, subtitleCallback: (SubtitleFile) -> Unit) {
        subtitles.forEach { (label, url) ->
            subtitleCallback(newSubtitleFile(label, url) {
                this.headers = playerHeaders().toMutableMap()
            })
        }
    }

    private data class OsSubtitle(
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("url") val url: String? = null,
    )

    private data class OsResponse(@JsonProperty("subtitles") val subtitles: List<OsSubtitle>? = null)

    /**
     * Subtitles from the OpenSubtitles Stremio addon: movie/<imdb> or series/<imdb>:S:E (episode
     * links carry the show's IMDb id). Each is passed with its language name only; CloudStream
     * numbers equal names itself ("English 1", "English 2", ...).
     */
    private suspend fun addSubtitles(link: TmdbLink, subtitleCallback: (SubtitleFile) -> Unit) {
        val imdb = link.imdbID?.takeIf { it.startsWith("tt") } ?: return
        val path = if (link.season != null && link.episode != null) {
            "series/$imdb:${link.season}:${link.episode}"
        } else {
            "movie/$imdb"
        }
        val subs = try {
            app.get("$OPENSUBTITLES_ADDON/subtitles/$path.json").parsedSafe<OsResponse>()?.subtitles
        } catch (e: Exception) {
            Log.d(TAG, "subtitles failed: $e")
            null
        }.orEmpty().filter { !it.url.isNullOrBlank() && !it.lang.isNullOrBlank() }

        subs.map { languageName(it.lang!!) to it.url!! }
            .sortedBy { it.first }
            .distinctBy { it.second }
            .forEach { (language, url) -> subtitleCallback(newSubtitleFile(language, url)) }
        Log.d(TAG, "subtitles: ${subs.size} for $path")
    }

    private fun languageName(code: String): String {
        val low = code.lowercase()
        // OpenSubtitles' own code for Brazilian Portuguese, not in CloudStream's table.
        if (low == "pob") return "Portuguese (Brazil)"
        // The addon uses ISO 639-2/B codes, which CloudStream's table leaves empty for these.
        val tag = BIBLIOGRAPHIC_TO_TERMINOLOGY[low] ?: low
        return SubtitleHelper.fromTagToEnglishLanguageName(tag) ?: code
    }

    private fun playerHeaders() = mapOf(
        "User-Agent" to BROWSER_UA,
        "Origin" to PLAYER_ORIGIN,
        "Referer" to PLAYER_REFERER,
    )

    private fun flikhubHeaders() = mapOf(
        "User-Agent" to BROWSER_UA,
        "Origin" to FLIKHUB_ORIGIN,
        "Referer" to FLIKHUB_REFERER,
    )

    private fun linkType(url: String): ExtractorLinkType {
        val path = url.substringBefore("?").lowercase()
        return when {
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }
    }

    private fun flikhubQuality(source: JSONObject): Int {
        val arr = source.optJSONArray("qualities") ?: return Qualities.Unknown.value
        for (i in 0 until arr.length()) {
            val label = arr.optJSONObject(i)?.trimmedString("quality") ?: continue
            val height = Regex("""(\d{3,4})""").find(label)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            return qualityOfHeight(height)
        }
        return Qualities.Unknown.value
    }

    private fun qualityOfResolution(resolution: String?): Int {
        val parts = resolution?.lowercase()?.split('x') ?: return Qualities.Unknown.value
        if (parts.size != 2) return Qualities.Unknown.value
        val width = parts[0].trim().toIntOrNull()
        val height = parts[1].trim().toIntOrNull()
        return qualityOfHeight(width ?: height ?: return Qualities.Unknown.value)
    }

    private fun qualityOfHeight(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1440 -> Qualities.P1440.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        height >= 240 -> Qualities.P240.value
        height >= 144 -> Qualities.P144.value
        else -> Qualities.Unknown.value
    }

    private fun JSONObject.httpUrl(key: String): String? =
        trimmedString(key)?.takeIf { it.startsWith("http") }

    private fun JSONObject.trimmedString(key: String): String? =
        (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val TAG = "Sweetfox"
        private const val PUNKFLIX = "https://punkflix.net"
        private const val FLIKHUB = "https://proxy1.flikhub.net"
        private const val PLAYER_ORIGIN = "https://player.vidqueen.st"
        private const val PLAYER_REFERER = "$PLAYER_ORIGIN/"
        private const val FLIKHUB_ORIGIN = "https://player.cinezo.live"
        private const val FLIKHUB_REFERER = "$FLIKHUB_ORIGIN/"
        private const val OPENSUBTITLES_ADDON = "https://opensubtitles-v3.strem.io"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private const val EMBED_TIMEOUT_MS = 18_000L
        private val MANIFEST_URL = Regex("""\.(m3u8|mpd)(\?|$)""")

        private const val STATE_JS = """
            (function () {
                return 'title=' + document.title + ' text=' + ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').slice(0, 100);
            })();
        """

        private val EMBEDS = listOf(
            Embed("Vidora", "vidora.ac", "autoplay=true"),
            Embed("VidUp", "vidup.to", "autoPlay=true"),
            Embed("VidLink", "vidlink.pro", "autoplay=true"),
        )

        // backup players SweetFox lists after VidQueen; Flikhub serves them behind its proxy
        private val FALLBACK_SOURCES = listOf("sadie", "berlin", "scarlet")

        private val BIBLIOGRAPHIC_TO_TERMINOLOGY = mapOf(
            "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho",
            "cze" to "ces", "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu",
            "gre" to "ell", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa",
            "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym",
        )
    }
}
