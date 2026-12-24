package com.indo

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * gfymultimedx.online.
 *
 * The catalog (home shelves, genres, search) is open. Film and episode pages answer with a redirect
 * to the home page unless the request carries the site as Referer.
 *
 * Playback goes through the site's own player and cannot be automated: each start asks for an
 * interactive Cloudflare Turnstile check ("Verify you are human"), then plays video ads, and only
 * then does the player get its source: a signed MP4 under /_media/local/, an HLS playlist, or (for
 * some titles) a Pixeldrain viewer, pixeldrain.com/d/<id>?embed, in an iframe. So loadLinks shows
 * the film page in a WebView on screen, presses the site's play button, and leaves the check to the
 * viewer. Once the player has its source, the window closes and the same URL is played in
 * CloudStream with the WebView's cookies; a Pixeldrain share is resolved to its video file through
 * Pixeldrain's public filesystem API.
 *
 * That WebView loads only the site, Cloudflare's check, hls.js, fonts and Pixeldrain; ad networks
 * and the site's VAST tag get an empty answer, and the page cannot navigate elsewhere. Without the
 * ad SDK the site's player skips the video ads itself and goes on to the film.
 */
class GfyMultimedx : MainAPI() {
    override var mainUrl = "https://gfymultimedx.online"
    override var name = "GfyMultimedx"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    // /film, /serial and /anime now redirect to the home page, which holds the shelves instead.
    override val mainPage = mainPageOf(
        HOME to "Beranda",
        "$mainUrl/genre/aksi" to "Aksi",
        "$mainUrl/genre/kengerian" to "Horor",
        "$mainUrl/genre/drama" to "Drama",
        "$mainUrl/genre/komedi" to "Komedi",
        "$mainUrl/genre/cerita-seru" to "Thriller"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == HOME) {
            if (page > 1) return newHomePageResponse(emptyList<HomePageList>(), false)
            val doc = app.get("$mainUrl/", headers = headers).document
            // Each shelf: section.cinema-shelf with an h2 title and a.web-media-link cards.
            val shelves = doc.select("section.cinema-shelf").mapNotNull { shelf ->
                val title = shelf.selectFirst("h2")?.text()?.trim().orEmpty()
                val items = shelf.select("a.web-media-link").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
                if (title.isBlank() || items.isEmpty()) null else HomePageList(title, items)
            }
            return newHomePageResponse(shelves, false)
        }
        val url = if (page <= 1) request.data else "${request.data}?page=$page"
        val doc = app.get(url, headers = headers).document
        val items = doc.select("a.web-media-link, a[href*='/film/']").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        val hasNext = doc.selectFirst("a[href*='page=${page + 1}']") != null
        return newHomePageResponse(HomePageList(request.name, items), hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$mainUrl/cari?q=$encoded"
        val doc = app.get(url, headers = headers).document
        return doc.select("a.web-media-link, a[href*='/film/']").mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
    }

    private fun cleanTitle(raw: String): String {
        return raw.replace(Regex("""^Poster\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^[▶★\s0-9.]+"""), "")
            .replace(Regex("""(?:Film|Serial|Anime)$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val rawHref = element.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null
        if (!rawHref.contains("/film/")) return null

        val href = fixUrlNull(rawHref) ?: return null

        val rawTitle = element.attr("data-web-title").ifBlank { null }
            ?: element.selectFirst("img")?.attr("alt")?.ifBlank { null }
            ?: element.text().trim()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = element.attr("data-web-backdrop").ifBlank { null }
            ?: element.selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } }

        val meta = element.attr("data-web-meta")
        val score = Regex("""★\s*([0-9.]+)""").find(meta)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(meta)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val tvType = when {
            meta.contains("Serial", ignoreCase = true) -> TvType.TvSeries
            meta.contains("Anime", ignoreCase = true) -> TvType.Anime
            else -> TvType.Movie
        }

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
            TvType.Anime -> newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
            }
        }
    }

    /** Film and episode pages redirect to the home page without the site as Referer. */
    private suspend fun getPage(url: String): Document {
        val response = app.get(url, headers = headers)
        val finalUrl = response.url.trimEnd('/')
        if (finalUrl == mainUrl && url.trimEnd('/') != mainUrl) {
            throw ErrorLoadingException("GfyMultimedx mengalihkan halaman ini ke beranda.")
        }
        return response.document
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = getPage(url)

        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
            ?: "GfyMultimedx"
        val title = cleanTitle(rawTitle.removeSuffix(" - gfymultimedx"))

        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content")
            ?: doc.selectFirst("video[poster]")?.attr("poster")
            ?: doc.selectFirst(".web-media-poster img, img")?.attr("src")

        val plot = doc.selectFirst("meta[property='og:description']")?.attr("content")?.trim()
            ?: doc.selectFirst(".synopsis, p")?.text()?.trim()

        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(doc.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
        val tags = doc.select("a[href*='/genre/']").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val epLinks = doc.select("a[href*='/season-'][href*='/episode-']")
        val isSeries = epLinks.isNotEmpty()

        return if (isSeries) {
            val episodes = epLinks.mapIndexedNotNull { index, a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@mapIndexedNotNull null
                val epText = a.text().trim().replace(Regex("""\s+"""), " ")

                val sMatch = Regex("""season-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)
                    ?: Regex("""S(\d+)""", RegexOption.IGNORE_CASE).find(epText)
                val eMatch = Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(epUrl)
                    ?: Regex("""E(\d+)""", RegexOption.IGNORE_CASE).find(epText)

                val sNum = sMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val eNum = eMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: (index + 1)
                val epName = epText.ifBlank { "S${sNum}E$eNum" }

                newEpisode(epUrl) {
                    this.name = epName
                    this.season = sNum
                    this.episode = eNum
                }
            }.distinctBy { it.data }.sortedWith(compareBy({ it.season }, { it.episode }))

            val isAnime = tags.any { it.contains("anime", ignoreCase = true) }
            val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

            newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Subtitles are plain <track> files on the page.
        runCatching { getPage(data) }.getOrNull()?.select("video#movie-player track[src], track[kind='subtitles'][src]")?.forEach { track ->
            val subUrl = fixUrlNull(track.attr("src")) ?: return@forEach
            val rawLang = track.attr("label").ifBlank { track.attr("srclang") }.ifBlank { "Indonesia" }
            val label = when (rawLang.lowercase()) {
                "id", "ind", "indonesia", "indonesian" -> "Indonesian"
                "en", "eng", "english" -> "English"
                else -> rawLang
            }
            subtitleCallback(newSubtitleFile(label, subUrl))
        }

        val caught = try {
            playThroughSite(data)
        } catch (e: Exception) {
            Log.d(TAG, "player window failed: $e")
            null
        } ?: return false

        if (caught.url.contains("pixeldrain.") || caught.url.contains("pixeldra.in")) {
            val file = resolvePixeldrain(caught.url) ?: return false
            callback(
                newExtractorLink(name, "$name Pixeldrain", file, type = ExtractorLinkType.VIDEO) {
                    this.referer = "https://pixeldrain.com/"
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }

        val linkHeaders = mutableMapOf<String, String>()
        caught.userAgent?.let { linkHeaders["User-Agent"] = it }
        runCatching { CookieManager.getInstance().getCookie(mainUrl) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { linkHeaders["Cookie"] = it }
        val isHls = caught.url.contains(".m3u8")
        callback(
            newExtractorLink(
                name,
                name,
                caught.url,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = data
                this.headers = linkHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    private class Caught(val url: String, val userAgent: String?)

    /**
     * pixeldrain.com/d/<id>[/sub/path]?embed is a filesystem share. Its ?stat answer lists the path
     * nodes (path[base_index] is the shared node) and, for a directory, its children; a file node is
     * served at /api/filesystem<node.path>. Returns the video file URL, or null.
     */
    private suspend fun resolvePixeldrain(viewerUrl: String): String? {
        val share = PIXELDRAIN_SHARE.find(viewerUrl)?.groupValues?.get(1) ?: run {
            Log.d(TAG, "pixeldrain: no share id in ${viewerUrl.take(80)}")
            return null
        }
        val statText = try {
            app.get("https://pixeldrain.com/api/filesystem/$share?stat", referer = "https://pixeldrain.com/").text
        } catch (e: Exception) {
            Log.d(TAG, "pixeldrain stat failed: $e")
            return null
        }
        return try {
            val stat = JSONObject(statText)
            val path = stat.getJSONArray("path")
            val base = path.getJSONObject(stat.optInt("base_index", path.length() - 1))
            val node = if (base.optString("type") == "file") base else {
                val children = stat.optJSONArray("children")
                (0 until (children?.length() ?: 0)).map { children!!.getJSONObject(it) }
                    .filter { it.optString("type") == "file" && (it.optString("file_type").startsWith("video/") || VIDEO_NAME.containsMatchIn(it.optString("name"))) }
                    .maxByOrNull { it.optLong("file_size") }
            }
            if (node == null) {
                Log.d(TAG, "pixeldrain: no video in ${statText.take(300)}")
                return null
            }
            val nodePath = node.optString("path").split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
            Log.d(TAG, "pixeldrain: ${node.optString("name")} ${node.optString("file_type")} ${node.optLong("file_size")} bytes")
            "https://pixeldrain.com/api/filesystem$nodePath"
        } catch (e: Exception) {
            Log.d(TAG, "pixeldrain stat not understood: $e ${statText.take(300)}")
            null
        }
    }

    /**
     * Loads [pageUrl] in a hidden WebView, presses the site's play button, passes the page's
     * Turnstile challenge when it solves itself, and waits until the player has its source:
     * the http(s) src of video#movie-player (direct MP4 or native HLS), or an .m3u8 request
     * when the page plays through hls.js. Nothing is drawn on screen.
     */
    private suspend fun playThroughSite(pageUrl: String): Caught? {
        val activity = CommonActivity.activity ?: run {
            Log.d(TAG, "no activity to host the hidden player")
            return null
        }
        val found = CompletableDeferred<Caught?>()
        var webView: WebView? = null
        Log.d(TAG, "hidden player: $pageUrl")
        withContext(Dispatchers.Main) {
            val blocked = java.util.concurrent.ConcurrentHashMap<String, Int>()
            val view = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                alpha = 0f
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        // Ads must not take the page elsewhere.
                        val host = request.url.host.orEmpty()
                        val keep = host == SITE_HOST || isChallengeHost(host)
                        if (!keep) Log.d(TAG, "navigation blocked: $host")
                        return !keep
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        Log.d(TAG, "player page finished: ${url.take(80)}")
                        view.evaluateJavascript(HIDDEN_CSS_JS, null)
                        view.evaluateJavascript(
                            "(function(){return 'title=' + document.title + ' ready=' + document.readyState + ' body=' + ((document.body && document.body.innerText) || '').replace(/\\s+/g, ' ').slice(0, 120);})()"
                        ) { raw -> Log.d(TAG, "player page: $raw") }
                    }

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        val host = request.url.host.orEmpty()
                        if (!isAllowed(host, request.url.path.orEmpty())) {
                            val n = (blocked[host] ?: 0) + 1
                            blocked[host] = n
                            if (n == 1) Log.d(TAG, "blocked: $host${(request.url.path ?: "").take(30)}")
                            return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                        if (TRACE_URL.containsMatchIn(url)) {
                            Log.d(TAG, "webview request: ${request.method} ${request.url.host}${(request.url.path ?: "").take(40)}")
                        }
                        if (PLAYLIST_URL.containsMatchIn(url) && !found.isCompleted) {
                            val ua = request.requestHeaders?.entries?.firstOrNull { it.key.equals("User-Agent", true) }?.value
                            found.complete(Caught(url, ua))
                        }
                        return null
                    }
                }
            }
            webView = view
            // Transparently attach so the page has a real viewport and accepts synthetic taps.
            runCatching {
                activity.addContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }.onFailure { Log.d(TAG, "hidden view attach failed: $it") }
            view.loadUrl(pageUrl, mapOf("Referer" to "$mainUrl/"))
        }

        var lastState = ""
        var lastChallenge = ""
        var lastTapAt = 0L
        var tapAttempt = 0
        fun tapTurnstile(view: WebView, info: String) {
            val parts = info.removePrefix("tap|").split(",")
            if (parts.size < 6) return
            val left = parts[0].toFloatOrNull() ?: return
            val top = parts[1].toFloatOrNull() ?: return
            val innerW = parts[4].toFloatOrNull()?.takeIf { it > 0f } ?: return
            val innerH = parts[5].toFloatOrNull()?.takeIf { it > 0f } ?: return
            val viewW = view.width.takeIf { it > 0 } ?: return
            val viewH = view.height.takeIf { it > 0 } ?: return
            val offsets = listOf(30f to 32f, 150f to 32f, 22f to 32f, 42f to 28f)
            val (ox, oy) = offsets[tapAttempt % offsets.size]
            val x = (left + ox) * viewW / innerW
            val y = (top + oy) * viewH / innerH
            val now = SystemClock.uptimeMillis()
            if (now - lastTapAt < 2200) return
            lastTapAt = now
            tapAttempt++
            val props = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
            val coords = MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
            }
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            val up = MotionEvent.obtain(now, now + 70, MotionEvent.ACTION_UP, 1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            view.dispatchTouchEvent(down)
            view.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            Log.d(TAG, "turnstile tap #$tapAttempt at ${x.toInt()},${y.toInt()}")
        }
        val caught = try {
            withTimeoutOrNull(WINDOW_TIMEOUT_MS) {
                // Every 1.5 s, unless the source comes first: press the play button when it is
                // shown and read the player's state and source.
                while (withTimeoutOrNull(1500) { found.await() } == null && !found.isCompleted) {
                    withContext(Dispatchers.Main) {
                        webView?.evaluateJavascript(PLAYER_JS) { raw ->
                            val state = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return@evaluateJavascript
                            if (state.startsWith("src:") || state.startsWith("pd:")) {
                                val url = state.substringAfter(':')
                                if (!found.isCompleted) found.complete(Caught(url, webView?.settings?.userAgentString))
                            } else if (state != lastState) {
                                lastState = state
                                Log.d(TAG, "page state: $state")
                            }
                            if (state.startsWith("check")) {
                                val view = webView
                                if (view != null && !found.isCompleted) {
                                    view.evaluateJavascript(CHALLENGE_JS) { rawInfo ->
                                        val info = runCatching { JSONTokener(rawInfo).nextValue() as? String }.getOrNull() ?: return@evaluateJavascript
                                        if (info != lastChallenge) {
                                            lastChallenge = info
                                            if (info.isNotBlank()) Log.d(TAG, "challenge: ${info.take(160)}")
                                        }
                                        if (info.startsWith("tap|")) {
                                            tapTurnstile(view, info)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                found.await()
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view ->
                    (view.parent as? ViewGroup)?.removeView(view)
                }
                webView?.stopLoading()
                webView?.destroy()
                webView = null
                Log.d(TAG, "hidden player closed")
            }
        }
        if (caught == null) Log.d(TAG, "no source, last page state: $lastState")
        else Log.d(TAG, "source: ${caught.url.substringBefore("?").take(60)}")
        return caught
    }

    companion object {
        private const val TAG = "GfyMultimedx"
        private const val HOME = "home"

        // The app cancels loadLinks after 2 minutes, so stop before that and clean up first.
        private const val WINDOW_TIMEOUT_MS = 90 * 1000L

        private val PLAYLIST_URL = Regex("""\.m3u8(\?|$)""")

        private val VIDEO_NAME = Regex("""\.(mp4|mkv|webm|m4v|mov)$""", RegexOption.IGNORE_CASE)

        private val PIXELDRAIN_SHARE = Regex("""(?:pixeldrain\.(?:com|net|nl)|pixeldra\.in)/d/([^?#]+)""")

        private val TRACE_URL = Regex("""gfymultimedx\.online/(_player|_security|_media)/""")

        private const val SITE_HOST = "gfymultimedx.online"

        // Hosts the player window may load: the site, Cloudflare's check, hls.js, fonts, Pixeldrain.
        private val ALLOWED_HOSTS = setOf(
            SITE_HOST, "challenges.cloudflare.com", "cdn.jsdelivr.net", "fonts.googleapis.com", "fonts.gstatic.com",
            "pixeldrain.com", "pixeldrain.net", "pixeldra.in", "pixeldrain.nl"
        )

        // Turnstile also loads from subdomains such as brunhild.challenges.cloudflare.com.
        private fun isChallengeHost(host: String) =
            host == "challenges.cloudflare.com" || host.endsWith(".challenges.cloudflare.com")

        private fun isAllowed(host: String, path: String): Boolean {
            val h = host.removePrefix("www.")
            if (isChallengeHost(h)) return true
            if (h !in ALLOWED_HOSTS) return false
            // The site's own VAST tag endpoint.
            return !(h == SITE_HOST && path.startsWith("/_ads/"))
        }

        private const val CHALLENGE_JS = """
            (function () {
                var modal = document.querySelector('.gfy-playback-check');
                if (!modal) return '';
                var res = document.querySelector('.gfy-playback-check__result');
                var txt = res ? (res.innerText || '').trim() : '';
                if (!/Selesaikan pemeriksaan/.test(txt)) return 'wait|' + txt.slice(0, 90);
                var ifr = document.querySelector('.gfy-playback-check__widget iframe');
                if (!ifr) return 'noiframe';
                var r = ifr.getBoundingClientRect();
                if (r.width < 20 || r.height < 20) return 'small|' + Math.round(r.width) + 'x' + Math.round(r.height);
                var vals = [r.left, r.top, r.width, r.height, window.innerWidth, window.innerHeight];
                return 'tap|' + vals.map(function (v) { return Math.round(v * 100) / 100; }).join(',');
            })();
        """

        // The hidden WebView has no layout of its own; give the challenge widget and card real
        // dimensions so Turnstile can render and solve in the background.
        private const val HIDDEN_CSS_JS = """
            (function () {
                if (document.getElementById('__gfyHiddenUi')) return;
                var st = document.createElement('style');
                st.id = '__gfyHiddenUi';
                st.textContent = '.gfy-playback-check{display:block!important;position:fixed!important;inset:0!important;padding:12px!important}'
                    + '.gfy-playback-check__card{width:360px!important;max-width:none!important;max-height:none!important;margin:0 auto!important}'
                    + '.gfy-playback-check__widget{display:block!important;width:320px!important;min-height:80px!important;margin:12px auto!important}'
                    + '.gfy-playback-check__widget iframe{display:block!important;width:300px!important;min-height:65px!important;margin:0 auto!important}';
                (document.head || document.documentElement).appendChild(st);
            })();
        """

        // Scrolls the player into view once, presses the site's own play/resume button when it is
        // shown (never while the check window is open), and returns "src:<url>" once the player has
        // an http(s) source, else a short state for the log.
        private const val PLAYER_JS = """
            (function () {
                var video = document.getElementById('movie-player');
                var src = video ? (video.currentSrc || video.getAttribute('src') || '') : '';
                if (/^https?:/.test(src)) return 'src:' + src;
                var viewer = document.querySelector('iframe.gfy-pixeldrain-iframe');
                if (viewer && /^https:\/\/[^\/]*pixeldra/.test(viewer.src || '')) return 'pd:' + viewer.src;
                if (video && !window.__gfyScrolled) { window.__gfyScrolled = true; video.scrollIntoView({ block: 'center' }); }
                var check = Array.prototype.some.call(document.querySelectorAll('h1, h2, h3, p, div'), function (e) {
                    return e.offsetParent !== null && e.children.length === 0 && /Satu langkah sebelum menonton/.test(e.innerText || '');
                });
                if (check) {
                    var result = document.querySelector('.gfy-playback-check__result');
                    var frames = document.querySelectorAll('.gfy-playback-check iframe').length;
                    var txt = result ? (result.innerText || '').replace(/\s+/g, ' ').slice(0, 110) : '';
                    return 'check frames=' + frames + ' ' + txt;
                }
                var now = Date.now();
                if (window.__gfyPressedAt && now - window.__gfyPressedAt < 5000) return 'pressed';
                var button = Array.prototype.find.call(document.querySelectorAll('button'), function (e) {
                    var t = (e.innerText || '').trim();
                    return !e.disabled && e.offsetParent !== null && /^(▶ Putar video|▶ Lanjutkan video|▶ Lanjutkan|Lanjutkan)$/.test(t);
                });
                if (button) { window.__gfyPressedAt = now; button.click(); return 'pressed ' + button.innerText.trim(); }
                var busy = Array.prototype.find.call(document.querySelectorAll('button'), function (e) {
                    return e.offsetParent !== null && /Memuat|Menyiapkan/.test(e.innerText || '');
                });
                if (busy) return 'busy ' + busy.innerText.trim();
                return 'waiting title=' + document.title.slice(0, 35) + ' ready=' + document.readyState
                    + ' buttons=' + document.querySelectorAll('button').length + ' video=' + (video ? '1' : '0');
            })();
        """
    }
}
