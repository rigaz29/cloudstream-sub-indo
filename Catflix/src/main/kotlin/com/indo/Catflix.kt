package com.indo

import android.content.Context
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL
import java.net.URLEncoder

/**
 * catflix.mov, a SvelteKit streaming site on TMDB ids. The catalog (home, search, details,
 * seasons and episodes) comes from TMDB through CloudStream's TmdbProvider.
 *
 * Its media pages are /media/tmdb-movie-<tmdb> and, for a series episode,
 * /media/tmdb-tv-<tmdb>/<TMDB season id>/<TMDB episode id> (the ids, not the season/episode
 * numbers; a TMDB season lookup gives both). The page loads its player and solves the site's
 * cap challenge, which stores a short-lived pass in the page's sessionStorage. That pass opens
 * the site's source API (edge.catflix.mov), whose sources return plain HLS masters on
 * edge.cinecat.eu. Their segments live on north.chandlerjaramillojxcs.workers.dev and are
 * refused unless Origin/Referer identify catflix.mov, so the link carries those headers plus
 * the captured WebView User-Agent. The source API sometimes returns expired URLs or decoy
 * playlists, so each candidate is probed (playlist plus first media bytes) before being emitted.
 * The site's own zcdn /play/ player is encrypted with a WASM segment decoder and is not used
 * here. Subtitles come from the OpenSubtitles Stremio addon.
 */
class Catflix(private val appContext: Context) : TmdbProvider() {
    override var name = "Catflix"
    override var mainUrl = "https://catflix.mov"
    override var lang = "en"
    override val hasMainPage = true
    override val useMetaLoadResponse = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private class CapSession(val pass: String, val userAgent: String)

    private data class ApiStream(val source: String, val url: String, val label: String?)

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

        val result = coroutineScope {
            // In parallel with the WebView, so the subtitles add no waiting.
            launch { addSubtitles(link, subtitleCallback) }
            try {
                val session = getCapSession(pageUrl) ?: return@coroutineScope null
                session to fetchStreams(id, season, episode, session)
            } catch (e: Exception) {
                Log.d(TAG, "sources failed: $e")
                null
            }
        } ?: return false
        val (session, streams) = result

        val linkHeaders = mapOf(
            "User-Agent" to session.userAgent,
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/",
        )
        val playable = validateStreams(streams, linkHeaders)
        Log.d(TAG, "playable: ${playable.size}/${streams.size}")
        val emitted = mutableSetOf<String>()
        playable.forEach { stream ->
            if (!emitted.add(stream.url)) return@forEach
            val sourceLabel = stream.source.replaceFirstChar { it.uppercase() }
            val linkName = listOfNotNull(sourceLabel, stream.label)
                .joinToString(" ")
                .trim()
            callback(
                newExtractorLink(
                    name,
                    "$name $linkName".trim(),
                    stream.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = linkHeaders.toMutableMap()
                    this.quality = qualityOf(stream.label)
                }
            )
        }
        Log.d(TAG, "links: ${emitted.size}")
        return emitted.isNotEmpty()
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

    private suspend fun getCapSession(pageUrl: String): CapSession? {
        var webView: WebView? = null
        var userAgent = BROWSER_UA
        Log.d(TAG, "webview start: $pageUrl")
        withContext(Dispatchers.Main) {
            val view = WebView(appContext)
            userAgent = view.settings.userAgentString?.takeIf { it.isNotBlank() } ?: BROWSER_UA
            view.apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                        if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            Log.d(TAG, "console: ${message.message().take(160)} (${message.sourceId().substringAfterLast('/').take(40)}:${message.lineNumber()})")
                        }
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        Log.d(TAG, "page finished: ${url.take(80)} title=${view.title}")
                    }
                }
                loadUrl(pageUrl, mapOf("Referer" to "$mainUrl/"))
            }
            webView = view
        }

        suspend fun evalString(js: String): String? {
            val result = CompletableDeferred<String?>()
            withContext(Dispatchers.Main) {
                val view = webView
                if (view == null) {
                    result.complete(null)
                } else {
                    view.evaluateJavascript(js) { raw ->
                        result.complete(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull())
                    }
                }
            }
            return result.await()
        }

        val capPass = try {
            withTimeoutOrNull(CAP_TIMEOUT_MS) {
                var lastState = ""
                var nextStateAt = 0L
                var found: String? = null
                while (found == null) {
                    val raw = evalString(CAP_PASS_JS)
                    found = raw?.let { text ->
                        runCatching { JSONObject(text).optString("value") }.getOrNull()
                    }?.takeIf { it.isNotBlank() }
                    val now = System.currentTimeMillis()
                    if (found == null && now >= nextStateAt) {
                        nextStateAt = now + 3000L
                        val state = evalString(STATE_JS)
                        if (state != null && state != lastState) {
                            lastState = state
                            Log.d(TAG, "page state: ${state.take(220)}")
                        }
                    }
                    if (found == null) delay(CAP_POLL_MS)
                }
                found
            }?.takeIf { it.isNotBlank() }
        } finally {
            withContext(Dispatchers.Main) {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }
        if (capPass == null) {
            Log.d(TAG, "no cap pass within ${CAP_TIMEOUT_MS / 1000} s")
            return null
        }
        Log.d(TAG, "cap pass ready (${capPass.length} chars)")
        return CapSession(capPass, userAgent)
    }

    private suspend fun fetchStreams(
        id: Int,
        season: Int?,
        episode: Int?,
        session: CapSession
    ): List<ApiStream> {
        val headers = mapOf(
            "User-Agent" to session.userAgent,
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/",
            "x-cap-pass" to session.pass,
        )
        val listResp = app.get("$SOURCES_API/sources", headers = headers)
        if (!listResp.isSuccessful) {
            Log.d(TAG, "sources list refused: HTTP ${listResp.code}")
            return emptyList()
        }
        val listed = runCatching { JSONObject(listResp.text) }.getOrNull()
        val sourcesArr = listed?.optJSONArray("sources") ?: return emptyList()
        val sourceNames = (0 until sourcesArr.length()).mapNotNull { i ->
            sourcesArr.optJSONObject(i)?.optString("name")?.trim()
                ?.takeIf { SOURCE_NAME.matches(it) }
        }.distinct()
        Log.d(TAG, "sources: ${sourceNames.joinToString()}")

        val query = buildString {
            append("tmdb=").append(id)
            if (season != null && episode != null) {
                append("&type=tv&season=").append(season).append("&episode=").append(episode)
            } else {
                append("&type=movie")
            }
        }
        val streams = coroutineScope {
            sourceNames.map { source ->
                async {
                    val found = mutableListOf<ApiStream>()
                    try {
                        val resp = app.get(
                            "$SOURCES_API/sources/${URLEncoder.encode(source, "UTF-8")}?$query",
                            headers = headers
                        )
                        if (!resp.isSuccessful) {
                            Log.d(TAG, "source $source: HTTP ${resp.code}")
                            return@async found
                        }
                        val arr = runCatching { JSONObject(resp.text).optJSONArray("streams") }.getOrNull()
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                if (!obj.optString("kind").equals("hls", ignoreCase = true)) continue
                                val url = obj.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
                                val label = obj.optString("label").trim().takeIf { it.isNotBlank() }
                                found += ApiStream(source, url, label)
                            }
                        }
                        Log.d(TAG, "source $source: ${found.size} streams")
                    } catch (e: Exception) {
                        Log.d(TAG, "source $source failed: $e")
                    }
                    found
                }
            }.awaitAll().flatten()
        }
        return streams
    }

    /**
     * Drops streams whose playlist or first media bytes are unusable. Some source entries come
     * back expired (HTTP 404) or as a decoy playlist pointing at TikTok images instead of video.
     */
    private suspend fun validateStreams(streams: List<ApiStream>, headers: Map<String, String>): List<ApiStream> {
        return coroutineScope {
            streams.map { stream ->
                async {
                    val ok = isPlayable(stream.url, headers)
                    Log.d(TAG, "check ${stream.source} ${stream.label.orEmpty()}: ${if (ok) "ok" else "skip"}")
                    if (ok) stream else null
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun isPlayable(url: String, headers: Map<String, String>): Boolean {
        val playlist = previewText(url, headers) ?: return false
        if (!playlist.trimStart().startsWith("#EXTM3U")) return false
        val lines = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            for (variant in lines.filter { !it.startsWith("#") }) {
                val variantUrl = resolveUrl(url, variant) ?: continue
                val variantText = previewText(variantUrl, headers) ?: continue
                if (variantText.contains("#EXTINF") && isFirstSegmentPlayable(variantUrl, variantText, headers)) {
                    return true
                }
            }
            return false
        }
        return lines.any { it.contains("#EXTINF") } && isFirstSegmentPlayable(url, playlist, headers)
    }

    private suspend fun previewText(url: String, headers: Map<String, String>): String? {
        return try {
            val http = app.get(url, headers = headers).okhttpResponse
            if (!http.isSuccessful) {
                Log.d(TAG, "check HTTP ${http.code}: ${url.substringAfter("://").take(70)}")
                http.close()
                return null
            }
            http.use { it.peekBody(PROBE_PLAYLIST_BYTES).string() }
        } catch (e: Exception) {
            Log.d(TAG, "check failed: ${url.substringAfter("://").take(60)} ($e)")
            null
        }
    }

    private suspend fun isFirstSegmentPlayable(
        playlistUrl: String,
        playlistText: String,
        headers: Map<String, String>
    ): Boolean {
        val first = playlistText.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false
        val segmentUrl = resolveUrl(playlistUrl, first) ?: return false
        return try {
            val http = app.get(segmentUrl, headers = headers + ("Range" to "bytes=0-63")).okhttpResponse
            if (!http.isSuccessful) {
                http.close()
                return false
            }
            val bytes = http.use { it.peekBody(32).bytes() }
            isMediaHead(bytes)
        } catch (_: Exception) {
            false
        }
    }

    private fun isMediaHead(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        // MPEG-TS packets begin with sync byte 0x47; ID3-prefixed TS is also used.
        if (bytes[0].toInt() == 0x47) return true
        if (bytes.size >= 4) {
            if (bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
            ) return true
            if (String(bytes, 0, 4, Charsets.ISO_8859_1) == "ID3") return true
        }
        // fMP4 boxes (ftyp/moof/styp/sidx/mdat/free/skip) have their type at byte 4.
        if (bytes.size >= 8) {
            val box = String(bytes, 4, 4, Charsets.ISO_8859_1)
            if (box in FMP4_BOXES) return true
        }
        return false
    }

    private fun resolveUrl(base: String, ref: String): String? {
        return runCatching { URL(URL(base), ref).toString() }.getOrNull()
    }

    private fun qualityOf(label: String?): Int {
        val height = label?.trim()?.lowercase()?.removeSuffix("p")?.toIntOrNull()
            ?: return Qualities.Unknown.value
        return when {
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
    }

    companion object {
        private const val TAG = "Catflix"
        private const val CAP_TIMEOUT_MS = 45_000L
        private const val CAP_POLL_MS = 500L
        private const val PROBE_PLAYLIST_BYTES = 16_384L
        private const val OPENSUBTITLES_ADDON = "https://opensubtitles-v3.strem.io"
        private const val TMDB_API = "https://api.themoviedb.org/3"
        private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val SOURCES_API = "https://edge.catflix.mov"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private val SOURCE_NAME = Regex("^[A-Za-z0-9_-]{1,40}$")
        private val FMP4_BOXES = setOf("ftyp", "moof", "styp", "sidx", "mdat", "free", "skip")

        private val BIBLIOGRAPHIC_TO_TERMINOLOGY = mapOf(
            "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho",
            "cze" to "ces", "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu",
            "gre" to "ell", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa",
            "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym",
        )

        private const val CAP_PASS_JS = """
            (function () {
                try { return sessionStorage.getItem('cap-pass') || ''; } catch (e) { return ''; }
            })();
        """

        private const val STATE_JS = """
            (function () {
                var text = document.body ? document.body.innerText.replace(/\s+/g, ' ').slice(0, 100) : '';
                return 'ready=' + document.readyState + ' title=' + document.title + ' text=' + text;
            })();
        """
    }
}
