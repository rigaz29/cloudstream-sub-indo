package com.indo

import android.content.Context
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.annotation.JsonProperty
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * catflix.mov, a SvelteKit streaming site on TMDB ids. The catalog (home, search, details,
 * seasons and episodes) comes from TMDB through CloudStream's TmdbProvider.
 *
 * Its media pages are /media/tmdb-movie-<tmdb> and, for a series episode,
 * /media/tmdb-tv-<tmdb>/<TMDB season id>/<TMDB episode id> (the ids, not the season/episode
 * numbers; a TMDB season lookup gives both). The page loads its player automatically, passes the
 * site's own challenge and loads an HLS master from a zcdn worker at /play/<video>/~<token>.
 *
 * loadLinks opens the page in a hidden WebView and takes the first /play/ request (master, no
 * _rb parameter). The manifest answers without cookies; the link carries the captured
 * User-Agent/Referer and the site as Origin. Subtitles come from the OpenSubtitles Stremio addon.
 */
class Catflix(private val appContext: Context) : TmdbProvider() {
    override var name = "Catflix"
    override var mainUrl = "https://catflix.mov"
    override var lang = "en"
    override val hasMainPage = true
    override val useMetaLoadResponse = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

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
        val pageUrl = if (season != null && episode != null) {
            val ids = resolveTvEpisodeIds(id, season, episode) ?: return false
            "$mainUrl/media/tmdb-tv-$id/${ids.first}/${ids.second}"
        } else {
            "$mainUrl/media/tmdb-movie-$id"
        }

        val caught = coroutineScope {
            // In parallel with the WebView, so the subtitles add no waiting.
            launch { addSubtitles(link, subtitleCallback) }
            try {
                catchPlaylist(pageUrl)
            } catch (e: Exception) {
                Log.d(TAG, "webview failed: $e")
                null
            }
        } ?: return false

        fun header(name: String) = caught.headers.entries
            .firstOrNull { it.key.equals(name, true) }?.value

        val linkHeaders = mutableMapOf<String, String>()
        linkHeaders["User-Agent"] = header("User-Agent")?.takeIf { it.isNotBlank() } ?: BROWSER_UA
        linkHeaders["Referer"] = header("Referer")?.takeIf { it.startsWith("http") } ?: "$mainUrl/"
        linkHeaders["Origin"] = header("Origin")?.takeIf { it.startsWith("http") } ?: mainUrl
        runCatching { CookieManager.getInstance().getCookie(caught.url) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { linkHeaders["Cookie"] = it }

        callback(
            newExtractorLink(
                name,
                "$name HLS",
                caught.url,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = linkHeaders["Referer"] ?: "$mainUrl/"
                this.headers = linkHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    /** TMDB gives a season its own id and every episode its own id; Catflix routes use both. */
    private suspend fun resolveTvEpisodeIds(tmdbId: Int, season: Int, episode: Int): Pair<String, String>? {
        return try {
            val url = "$TMDB_API/tv/$tmdbId/season/$season?api_key=$TMDB_API_KEY&language=en-US"
            val json = JSONObject(app.get(url).text)
            val seasonId = json.optString("id", "").trim()
            val episodes = json.optJSONArray("episodes") ?: return null
            var episodeId = ""
            for (i in 0 until episodes.length()) {
                val ep = episodes.optJSONObject(i) ?: continue
                if (ep.optInt("episode_number", 0) == episode) {
                    episodeId = ep.optString("id", "").trim()
                    break
                }
            }
            if (seasonId.isBlank() || episodeId.isBlank()) {
                Log.d(TAG, "tmdb ids not found for tv $tmdbId season $season episode $episode")
                null
            } else seasonId to episodeId
        } catch (e: Exception) {
            Log.d(TAG, "tmdb ids failed: $e")
            null
        }
    }

    private class Caught(val url: String, val headers: Map<String, String>)

    private data class OsSubtitle(
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("url") val url: String? = null,
    )

    private data class OsResponse(@JsonProperty("subtitles") val subtitles: List<OsSubtitle>? = null)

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
        if (low == "pob") return "Portuguese (Brazil)"
        val tag = BIBLIOGRAPHIC_TO_TERMINOLOGY[low] ?: low
        return SubtitleHelper.fromTagToEnglishLanguageName(tag) ?: code
    }

    private suspend fun catchPlaylist(pageUrl: String): Caught? {
        val found = CompletableDeferred<Caught>()
        var webView: WebView? = null
        var consoleErrors = 0
        Log.d(TAG, "webview start: $pageUrl")
        withContext(Dispatchers.Main) {
            webView = WebView(appContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                        if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR && consoleErrors++ < 10) {
                            Log.d(TAG, "console: ${message.message().take(160)} (${message.sourceId().substringAfterLast('/').take(40)}:${message.lineNumber()})")
                        }
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        Log.d(TAG, "page finished: ${url.take(80)} title=${view.title}")
                    }

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        val isMaster = url.contains("/play/") && !url.contains("_rb=")
                        if (isMaster && !found.isCompleted) {
                            found.complete(Caught(url, request.requestHeaders ?: emptyMap()))
                        }
                        return null
                    }
                }
                loadUrl(pageUrl, mapOf("Referer" to "$mainUrl/"))
            }
        }
        var lastState = ""
        val caught = withTimeoutOrNull(CATCH_TIMEOUT_MS) {
            while (withTimeoutOrNull(3000) { found.await() } == null) {
                withContext(Dispatchers.Main) {
                    webView?.evaluateJavascript(STATE_JS) { state ->
                        if (state != lastState) {
                            lastState = state
                            Log.d(TAG, "page state: ${state.take(220)}")
                        }
                    }
                }
            }
            found.await()
        }
        withContext(Dispatchers.Main) {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
        if (caught == null) Log.d(TAG, "no playlist within ${CATCH_TIMEOUT_MS / 1000} s, last page state: $lastState")
        else Log.d(TAG, "stream: ${caught.url.substringAfter("://").substringBefore("/")}")
        return caught
    }

    companion object {
        private const val TAG = "Catflix"
        private const val CATCH_TIMEOUT_MS = 45_000L
        private const val OPENSUBTITLES_ADDON = "https://opensubtitles-v3.strem.io"
        private const val TMDB_API = "https://api.themoviedb.org/3"
        private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val BIBLIOGRAPHIC_TO_TERMINOLOGY = mapOf(
            "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho",
            "cze" to "ces", "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu",
            "gre" to "ell", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa",
            "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym",
        )

        private const val STATE_JS = """
            (function () {
                var text = document.body ? document.body.innerText.replace(/\s+/g, ' ').slice(0, 100) : '';
                return 'ready=' + document.readyState + ' title=' + document.title + ' text=' + text;
            })();
        """
    }
}
