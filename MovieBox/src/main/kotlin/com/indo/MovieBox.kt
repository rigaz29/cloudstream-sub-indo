package com.indo

import android.content.Context
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicReference

/**
 * MovieBox (officialmoviebox.com; themoviebox.org redirects there).
 *
 * The site reads its catalog from h5-api.aoneroom.com with a guest token that the API hands out in
 * the x-user header; this plugin makes the same calls for home, search, details and subtitles.
 *
 * The streams are left to the site's own player: its play call runs in an encrypted session
 * (play/crypto/session, subject/play/v2) that belongs to the page. loadLinks opens the watch page in
 * a hidden WebView, takes the MP4 the player loads, then picks the other resolutions in the player's
 * quality menu and takes the URL each one loads. The CDN wants the site as Referer (429 without).
 * If the player loads a DASH manifest instead, that becomes the link, with the X-MB-Token header the
 * page sent for it.
 */
class MovieBox(private val appContext: Context) : MainAPI() {
    override var mainUrl = "https://officialmoviebox.com"
    private val apiBase = "https://h5-api.aoneroom.com"

    override var name = "MovieBox"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private var guestToken: String? = null

    override val mainPage = mainPageOf(
        "872031290915189720" to "Trending",
        "4380734070238626200" to "K-Drama: New Release",
        "6528093688173053896" to "Trending Indonesia"
    )

    private val baseHeaders = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
        "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}",
        "X-Request-Lang" to "en"
    )

    /** The guest token the API gives every visitor (x-user header of the home call). */
    private suspend fun token(refresh: Boolean = false): String {
        if (!refresh) guestToken?.let { return it }
        val host = mainUrl.substringAfter("://").substringBefore("/")
        val resp = app.get("$apiBase/wefeed-h5api-bff/home?host=$host", headers = baseHeaders, referer = "$mainUrl/")
        val token = tryParseJson<Map<String, Any?>>(resp.headers["x-user"] ?: "")?.get("token")?.toString()
        if (!token.isNullOrBlank()) guestToken = token
        else Log.d(TAG, "no guest token in the home answer")
        return guestToken.orEmpty()
    }

    private fun authHeaders(token: String) = baseHeaders + mapOf("Authorization" to "Bearer $token")

    private fun isOk(raw: String?) = tryParseJson<Map<String, Any?>>(raw ?: "")?.get("code")?.toString()?.let { it == "0" || it == "0.0" } == true

    /** GET on the catalog API with the guest token; asks for a new token once if the answer is not ok. */
    private suspend fun apiGet(path: String): String {
        var raw = app.get("$apiBase$path", headers = authHeaders(token()), referer = "$mainUrl/").text
        if (!isOk(raw)) {
            raw = app.get("$apiBase$path", headers = authHeaders(token(refresh = true)), referer = "$mainUrl/").text
        }
        return raw
    }

    private suspend fun apiPost(path: String, body: String): String {
        val headers = authHeaders(token()) + mapOf("Content-Type" to "application/json")
        var raw = app.post("$apiBase$path", json = JsonAsString(body), headers = headers, referer = "$mainUrl/").text
        if (!isOk(raw)) {
            val retry = authHeaders(token(refresh = true)) + mapOf("Content-Type" to "application/json")
            raw = app.post("$apiBase$path", json = JsonAsString(body), headers = retry, referer = "$mainUrl/").text
        }
        return raw
    }

    private fun detailPathFromUrl(url: String): String {
        return url.substringBefore("?").substringAfterLast("/")
    }

    private fun toTvType(subjectType: Int?): TvType = when (subjectType) {
        2 -> TvType.Anime
        3 -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun toInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.toInt()
        is Double -> v.toInt()
        is Float -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun toSubjectList(raw: String): List<Map<String, Any?>> {
        val root = tryParseJson<Map<String, Any?>>(raw) ?: return emptyList()
        val data = root["data"] as? Map<*, *> ?: return emptyList()
        val list = data["subjectList"] as? List<*> ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return list.mapNotNull { it as? Map<String, Any?> }
    }

    private fun toSearchResponseFromSubject(s: Map<String, Any?>): SearchResponse? {
        val path = s["detailPath"]?.toString()?.ifBlank { null } ?: return null
        val title = s["title"]?.toString()?.ifBlank { null } ?: return null
        val subjectType = toInt(s["subjectType"])
        val tvType = toTvType(subjectType)
        val cover = (s["cover"] as? Map<*, *>)?.get("url")?.toString()
        val imdbRating = s["imdbRatingValue"]?.toString()?.toDoubleOrNull()

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.TvSeries) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
            TvType.Anime -> newAnimeSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.Anime) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
            else -> newMovieSearchResponse(title, "$mainUrl/moviesDetail/$path", TvType.Movie) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val raw = apiGet("/wefeed-h5api-bff/ranking-list/content?id=${request.data}&page=$page&perPage=12")
        val items = toSubjectList(raw)
            .mapNotNull { toSearchResponseFromSubject(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val allItems = mutableListOf<Map<String, Any?>>()
        var page = 1
        var hasMore = true
        while (page <= MAX_SEARCH_PAGES && hasMore) {
            val keyword = query.replace("\\", "\\\\").replace("\"", "\\\"")
            val raw = apiPost("/wefeed-h5api-bff/subject/search", """{"keyword":"$keyword","page":$page,"perPage":28,"subjectType":0}""")
            val data = tryParseJson<Map<String, Any?>>(raw)?.get("data") as? Map<*, *> ?: break
            hasMore = (data["pager"] as? Map<*, *>)?.get("hasMore") as? Boolean ?: false
            val items = data["items"] as? List<*> ?: emptyList<Any>()
            if (items.isEmpty()) break
            @Suppress("UNCHECKED_CAST")
            allItems.addAll(items.mapNotNull { it as? Map<String, Any?> })
            page++
        }
        return allItems
            .distinctBy { it["detailPath"]?.toString() }
            .filter { it["detailPath"]?.toString()?.isNotBlank() == true }
            .mapNotNull { toSearchResponseFromSubject(it) }
    }

    override suspend fun load(url: String): LoadResponse {
        val detailPath = detailPathFromUrl(url)
        val raw = apiGet("/wefeed-h5api-bff/detail?detailPath=$detailPath")

        val root = tryParseJson<Map<String, Any?>>(raw) ?: throw ErrorLoadingException("Invalid detail response")
        val data = root["data"] as? Map<*, *> ?: throw ErrorLoadingException("Missing data")
        val subject = data["subject"] as? Map<*, *> ?: throw ErrorLoadingException("Missing subject")
        val resource = data["resource"] as? Map<*, *>

        val title = subject["title"]?.toString() ?: throw ErrorLoadingException("Title not found")
        val subjectId = subject["subjectId"]?.toString().orEmpty()
        val tvType = toTvType(toInt(subject["subjectType"]))
        val imdbRating = subject["imdbRatingValue"]?.toString()?.toDoubleOrNull()
        val plot = subject["description"]?.toString()
        val poster = (subject["cover"] as? Map<*, *>)?.get("url")?.toString()
        val tags = subject["genre"]?.toString()?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val year = subject["releaseDate"]?.toString()?.take(4)?.toIntOrNull()
        val pageUrl = "$mainUrl/moviesDetail/$detailPath"

        val seasons = (resource?.get("seasons") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            .orEmpty()

        val isSeriesLike = seasons.isNotEmpty() && (toInt(seasons.first()["maxEp"]) ?: 0) > 1

        if (isSeriesLike) {
            val episodes = mutableListOf<Episode>()
            seasons.forEach { s ->
                val seasonNo = toInt(s["se"]) ?: return@forEach
                val allEp = s["allEp"]?.toString()
                val eps = if (!allEp.isNullOrBlank()) {
                    allEp.split(',').mapNotNull { it.trim().toIntOrNull() }
                } else {
                    (1..(toInt(s["maxEp"]) ?: 0)).toList()
                }
                eps.forEach { ep ->
                    episodes.add(newEpisode("$pageUrl?sid=$subjectId&se=$seasonNo&ep=$ep") {
                        this.season = seasonNo
                        this.episode = ep
                        this.name = "Episode $ep"
                    })
                }
            }

            return newTvSeriesLoadResponse(title, pageUrl, tvType, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
                this.score = Score.from10(imdbRating)
            }
        }

        val firstSeason = seasons.firstOrNull()
        val defaultSe = toInt(firstSeason?.get("se")) ?: 0
        val defaultEp = if ((toInt(firstSeason?.get("maxEp")) ?: 0) >= 1) 1 else 0

        return newMovieLoadResponse(title, pageUrl, tvType, "$pageUrl?sid=$subjectId&se=$defaultSe&ep=$defaultEp") {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.score = Score.from10(imdbRating)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val detailPath = detailPathFromUrl(data)
        val sid = Regex("[?&](?:sid|id)=([^&]+)").find(data)?.groupValues?.getOrNull(1)
        var se = Regex("[?&](?:se|detailSe)=(\\d+)").find(data)?.groupValues?.getOrNull(1) ?: "0"
        var ep = Regex("[?&](?:ep|detailEp)=(\\d+)").find(data)?.groupValues?.getOrNull(1) ?: "0"

        val detData = tryParseJson<Map<String, Any?>>(apiGet("/wefeed-h5api-bff/detail?detailPath=$detailPath"))?.get("data") as? Map<*, *>
        val detSubject = detData?.get("subject") as? Map<*, *>
        val detResource = detData?.get("resource") as? Map<*, *>

        val subjectId = sid?.ifBlank { null } ?: detSubject?.get("subjectId")?.toString().orEmpty()
        if (subjectId.isBlank()) return false

        if (se == "0" && ep == "0") {
            val firstS = (detResource?.get("seasons") as? List<*>)?.mapNotNull { it as? Map<*, *> }?.firstOrNull()
            if (firstS != null && (toInt(firstS["se"]) ?: 0) >= 1) {
                se = (toInt(firstS["se"]) ?: 1).toString()
                ep = if ((toInt(firstS["maxEp"]) ?: 0) >= 1) "1" else "0"
            }
        }

        // Dubs are separate subjects (audio or subtitle versions); try the original and the
        // Indonesian and English ones.
        val dubs = (detSubject?.get("dubs") as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
            .filter { d ->
                val code = d["lanCode"]?.toString()?.lowercase().orEmpty()
                d["original"] == true || code.startsWith("id") || code.startsWith("in") || code.startsWith("en")
            }
            .ifEmpty { listOf(mapOf<String, Any?>("subjectId" to subjectId, "lanName" to "Original")) }

        // All versions at once, each in its own WebView; links go out as soon as they are known.
        val results = coroutineScope {
            dubs.take(MAX_VERSIONS).mapNotNull { dub ->
                val dubId = dub["subjectId"]?.toString() ?: return@mapNotNull null
                val dubName = dub["lanName"]?.toString()?.takeIf { dubs.size > 1 }
                val dubPath = dub["detailPath"]?.toString()?.ifBlank { null } ?: detailPath
                val seParam = if (se == "0") "" else se
                val epParam = if (ep == "0") "" else ep
                val watchPage = "$mainUrl/movies/$dubPath?id=$dubId&type=/movie/detail&detailSe=$seParam&detailEp=$epParam&lang=en"
                async {
                    val label = dub["lanName"]?.toString() ?: "Original"
                    val result = runCatching { playOnSite(watchPage, label, dubName, callback) }
                        .onFailure { Log.d(TAG, "$label failed: $it") }
                        .getOrDefault(Played(0, null))
                    Triple(dub["original"] == true, label, result)
                }
            }.awaitAll()
        }

        // Subtitles of one version only, the original first: the dubs carry the same languages again.
        var subtitles = 0
        for ((_, label, played) in results.sortedByDescending { it.first }) {
            val captionUrl = played.captionUrl ?: continue
            subtitles = addSubtitles(captionUrl, subtitleCallback)
            Log.d(TAG, "$label: $subtitles subtitles")
            if (subtitles > 0) break
        }
        val found = results.sumOf { it.third.links }
        Log.d(TAG, "links: $found, subtitles: $subtitles")
        return found > 0
    }

    private class Played(val links: Int, val captionUrl: String?)

    private class Manifest(val url: String, val token: String?)

    /** Plays [watchPage] in a hidden WebView and emits one link per resolution in the player's menu. */
    private suspend fun playOnSite(
        watchPage: String,
        label: String,
        dubName: String?,
        callback: (ExtractorLink) -> Unit
    ): Played {
        val caption = AtomicReference<String?>(null)
        val manifest = AtomicReference<Manifest?>(null)
        var webView: WebView? = null
        var links = 0
        val startedAt = System.currentTimeMillis()

        suspend fun evalString(js: String): String? {
            val result = CompletableDeferred<String?>()
            withContext(Dispatchers.Main) {
                webView?.evaluateJavascript(js) { raw -> result.complete(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()) }
                    ?: result.complete(null)
            }
            return withTimeoutOrNull(EVAL_TIMEOUT_MS) { result.await() }
        }

        suspend fun state(): PlayerState {
            val json = runCatching { JSONObject(evalString(STATE_JS) ?: "{}") }.getOrDefault(JSONObject())
            val items = json.optJSONArray("items")
            return PlayerState(
                json.optString("src"),
                json.optString("current"),
                (0 until (items?.length() ?: 0)).map { items!!.getString(it) }
            )
        }

        try {
            val userAgent = withContext(Dispatchers.Main) {
                val view = WebView(appContext)
                webView = view
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.settings.mediaPlaybackRequiresUserGesture = false
                view.layout(0, 0, 1080, 1920)
                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        // Only the GETs: the CORS preflight (OPTIONS) comes first and has no token.
                        if (request.method != "GET") return null
                        if (url.contains("/subject/caption?")) caption.compareAndSet(null, url)
                        if (request.url.path?.endsWith(".mpd") == true) {
                            val token = request.requestHeaders?.entries?.firstOrNull { it.key.equals("X-MB-Token", true) }?.value
                            manifest.compareAndSet(null, Manifest(url, token))
                        }
                        return null
                    }
                }
                view.loadUrl(watchPage)
                view.settings.userAgentString
            }

            suspend fun emit(url: String, kind: String, height: Int?, type: ExtractorLinkType, extra: Map<String, String> = emptyMap()) {
                links++
                val text = listOfNotNull(name, dubName, kind, height?.let { "${it}p" }).joinToString(" ")
                callback(newExtractorLink(name, text, url, type = type) {
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("User-Agent" to userAgent) + extra
                    this.quality = height ?: Qualities.Unknown.value
                })
            }

            // The player starts by itself at one of the resolutions.
            var now = state()
            while (!now.src.startsWith("http") && manifest.get() == null) {
                if (System.currentTimeMillis() - startedAt > START_WAIT_MS) {
                    Log.d(TAG, "$label: the player loaded no video")
                    return Played(0, caption.get())
                }
                delay(POLL_MS)
                now = state()
            }
            manifest.get()?.let {
                // .../dash/<subject>_<season>_<episode>_1080_h265_188/index_web.mpd
                val height = Regex("_(\\d{3,4})_h26\\d").find(it.url)?.groupValues?.get(1)?.toIntOrNull()
                emit(it.url, "DASH", height, ExtractorLinkType.DASH, it.token?.let { t -> mapOf("X-MB-Token" to t) }.orEmpty())
            }

            if (now.src.startsWith("http")) {
                // The menu shows up just after the video.
                val menuUntil = System.currentTimeMillis() + MENU_WAIT_MS
                while (now.items.isEmpty() && System.currentTimeMillis() < menuUntil) {
                    delay(POLL_MS)
                    now = state()
                }
                val taken = hashSetOf(now.src)
                emit(now.src, "MP4", heightOf(now.current), ExtractorLinkType.VIDEO)
                for (item in now.items.filter { it != now.current }) {
                    evalString(PICK_JS.replace("__NAME__", JSONObject.quote(item)))
                    val until = System.currentTimeMillis() + PICK_WAIT_MS
                    var src = ""
                    while (System.currentTimeMillis() < until) {
                        src = state().src
                        if (src.startsWith("http") && src !in taken) break
                        delay(POLL_MS)
                    }
                    if (src.startsWith("http") && taken.add(src)) emit(src, "MP4", heightOf(item), ExtractorLinkType.VIDEO)
                    else Log.d(TAG, "$label: $item gave no new video")
                }
            }
            Log.d(TAG, "$label: $links links of ${now.items} in ${System.currentTimeMillis() - startedAt} ms")
            return Played(links, caption.get())
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }
    }

    private class PlayerState(val src: String, val current: String, val items: List<String>)

    private fun heightOf(label: String): Int? = Regex("\\d{3,4}").find(label)?.value?.toIntOrNull()

    /** The subtitles behind the caption call the page made, asked again with the guest token. */
    private suspend fun addSubtitles(captionUrl: String, subtitleCallback: (SubtitleFile) -> Unit): Int {
        val raw = apiGet(captionUrl.removePrefix(apiBase))
        val captions = ((tryParseJson<Map<String, Any?>>(raw)?.get("data") as? Map<*, *>)?.get("captions") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }.orEmpty()
        val urls = HashSet<String>()
        captions.forEach { cap ->
            val url = cap["url"]?.toString()?.takeIf { it.isNotBlank() } ?: return@forEach
            if (urls.add(url)) subtitleCallback(newSubtitleFile(languageName(cap["lan"]?.toString(), cap["lanName"]?.toString()), url))
        }
        return urls.size
    }

    /** "in_id" -> Indonesian, "en" -> English, ...; falls back to the site's own (native) name. */
    private fun languageName(code: String?, siteName: String?): String {
        val c = code?.lowercase().orEmpty()
        return SubtitleHelper.fromTagToEnglishLanguageName(c)
            ?: SubtitleHelper.fromTagToEnglishLanguageName(c.substringBefore('_'))
            ?: siteName?.ifBlank { null }
            ?: code ?: "Unknown"
    }

    companion object {
        private const val TAG = "MovieBox"
        private const val MAX_SEARCH_PAGES = 10
        private const val MAX_VERSIONS = 3
        private const val START_WAIT_MS = 30_000L
        private const val MENU_WAIT_MS = 4_000L
        private const val PICK_WAIT_MS = 4_000L
        private const val EVAL_TIMEOUT_MS = 5_000L
        private const val POLL_MS = 250L

        // Mutes the hidden player and reads its video URL and quality menu (Artplayer).
        private const val STATE_JS = """(function () {
            document.querySelectorAll('video, audio').forEach(function (m) { m.muted = true; });
            var v = document.querySelector('.art-video-player video') || document.querySelector('video');
            var items = Array.from(document.querySelectorAll('.art-control-quality .art-selector-item'));
            var current = items.find(function (e) { return e.classList.contains('art-current'); });
            return JSON.stringify({
                src: v ? (v.src || v.currentSrc || '') : '',
                current: current ? current.textContent.trim() : '',
                items: items.map(function (e) { return e.textContent.trim(); })
            });
        })()"""

        private const val PICK_JS = """(function () {
            var e = Array.from(document.querySelectorAll('.art-control-quality .art-selector-item'))
                .find(function (x) { return x.textContent.trim() === __NAME__; });
            if (e) e.click();
            return e ? 'ok' : 'missing';
        })()"""
    }
}
