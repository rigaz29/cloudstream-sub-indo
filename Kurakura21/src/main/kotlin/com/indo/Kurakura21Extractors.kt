package com.indo

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TAG = "Kurakura21"
internal const val KURAKURA_UA =
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
private const val KURAKURA_SITE_REFERER = "https://kurakura21.net/"

internal fun kurakuraHostOf(url: String): String {
    return runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }?.lowercase()
        ?: Regex("""^https?://([^/?#:]+)""").find(url)?.groupValues?.get(1)?.lowercase()
        ?: url.lowercase()
}

private fun originOf(url: String): String {
    val fromUri = runCatching {
        val u = URI(url)
        if (u.scheme != null && u.authority != null) "${u.scheme}://${u.authority}" else null
    }.getOrNull()
    if (!fromUri.isNullOrBlank()) return fromUri
    val m = Regex("""^(https?://[^/?#]+)""").find(url)?.groupValues?.get(1)
    if (m != null) return m
    val host = kurakuraHostOf(url)
    return if (host.startsWith("http")) host else "https://$host"
}

private fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim()
    require(clean.length % 2 == 0) { "invalid hex length" }
    return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

private fun ByteArray.toHex(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * F4Stream (k21cdn.click). The embed page has .player-wrap[data-api="/api/play/<id>"]. Asking that
 * API with ab=0 gives a short-lived /v/<token> redirect to the HLS master (playlist.txt). The
 * master and its variants require the embed page as Referer.
 */
internal suspend fun kurakuraResolveF4Stream(
    src: String,
    serverLabel: String,
    callback: (ExtractorLink) -> Unit,
    embedDoc: Document? = null
): Boolean {
    val origin = originOf(src)
    val doc = embedDoc ?: runCatching {
        app.get(src, headers = mapOf("User-Agent" to KURAKURA_UA, "Referer" to KURAKURA_SITE_REFERER)).document
    }.getOrNull() ?: return false

    val apiPath = doc.selectFirst(".player-wrap[data-api], [data-api]")?.attr("data-api")?.trim().orEmpty()
    if (!apiPath.startsWith("/api/play/")) {
        Log.d(TAG, "f4s: no data-api on $src")
        return false
    }
    val apiUrl = when {
        apiPath.startsWith("http") -> apiPath
        apiPath.startsWith("/") -> origin + apiPath
        else -> "$origin/$apiPath"
    }
    val apiHeaders = mapOf(
        "User-Agent" to KURAKURA_UA,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to src,
        "Origin" to origin
    )
    val separator = if (apiUrl.contains("?")) "&" else "?"
    val body = runCatching {
        app.get(
            "$apiUrl${separator}ab=0&sb=1&r=${URLEncoder.encode(KURAKURA_SITE_REFERER, "UTF-8")}",
            headers = apiHeaders
        ).text
    }.getOrNull().orEmpty()
    val json = runCatching { JSONObject(body) }.getOrNull()
    if (json == null) {
        Log.d(TAG, "f4s: api gave no json (${body.take(80)})")
        return false
    }

    val signedUrl = json.optString("url").trim()
    var streamUrl = json.optString("src").trim()
    if (signedUrl.isNotBlank()) {
        val redirectUrl = if (signedUrl.startsWith("http")) signedUrl else origin + signedUrl
        runCatching {
            val loc = app.get(redirectUrl, headers = apiHeaders, allowRedirects = false)
                .okhttpResponse.header("Location")
            if (!loc.isNullOrBlank()) streamUrl = if (loc.startsWith("http")) loc else origin + loc
        }.onFailure { Log.d(TAG, "f4s: redirect failed: $it") }
    }
    if (streamUrl.isBlank()) {
        Log.d(TAG, "f4s: no stream url")
        return false
    }

    val isFile = json.optString("type").trim() == "file" ||
        Regex("""\.(mp4|webm)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(streamUrl)
    val linkHeaders = mapOf(
        "User-Agent" to KURAKURA_UA,
        "Referer" to src,
        "Origin" to origin
    )
    callback(
        newExtractorLink(
            "Kurakura21",
            "Kurakura21 $serverLabel",
            streamUrl,
            type = if (isFile) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
        ) {
            this.referer = src
            this.headers = linkHeaders
            this.quality = Qualities.Unknown.value
        }
    )
    Log.d(TAG, "f4s: link on ${kurakuraHostOf(streamUrl)}")
    return true
}

// Turbovio (turtle4up.top) encrypts the slug for /api/stream/tracking with a fixed AES key and
// hostname-based IV, and sends the player config (stream.hls, ...) encrypted in x-tracking.
private const val TURBOVIO_KEY_HEX = "1d54a1d53c1d56e1d6811d53c1d6831d"
private const val TURBOVIO_SALT_HEX = "1f5101f5dd1f5111f6aa1f6e126a1"

private fun turbovioKey(): ByteArray = hexToBytes(TURBOVIO_KEY_HEX)

private fun turbovioIv(host: String): ByteArray {
    val hostHex = host.lowercase().toByteArray(Charsets.UTF_8).toHex()
    val ivHex = (TURBOVIO_SALT_HEX + hostHex).let {
        if (it.length > 32) it.take(32) else it.padEnd(32, '0')
    }
    return hexToBytes(ivHex)
}

private fun turbovioEncrypt(plain: String, host: String): String? = runCatching {
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(turbovioKey(), "AES"), IvParameterSpec(turbovioIv(host)))
    cipher.doFinal(plain.toByteArray(Charsets.UTF_8)).toHex()
}.getOrNull()

private fun turbovioDecrypt(hex: String, host: String): String? = runCatching {
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(turbovioKey(), "AES"), IvParameterSpec(turbovioIv(host)))
    String(cipher.doFinal(hexToBytes(hex)), Charsets.UTF_8)
}.getOrNull()

internal suspend fun kurakuraResolveTurbovio(
    src: String,
    serverLabel: String,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val uri = runCatching { URI(src) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: kurakuraHostOf(src)
    val slug = uri.path.orEmpty().trimEnd('/').substringAfterLast('/')
    if (slug.isBlank()) return false
    val origin = originOf(src)
    val encrypted = turbovioEncrypt(slug, host)
    if (encrypted == null) {
        Log.d(TAG, "turbovio: encrypt failed")
        return false
    }
    val headers = mapOf(
        "User-Agent" to KURAKURA_UA,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to src,
        "Origin" to origin
    )
    val response = runCatching {
        app.get("$origin/api/stream/tracking?c=$encrypted&transport=body", headers = headers)
    }.getOrNull() ?: return false

    var tracking = response.okhttpResponse.header("x-tracking")?.trim().orEmpty()
    if (tracking.isBlank()) {
        val body = response.text
        runCatching { JSONObject(body) }.getOrNull()?.let { j ->
            tracking = j.optString("tracking").takeIf { it != "null" && it.isNotBlank() }
                ?: j.optJSONObject("data")?.optString("tracking")?.takeIf { it != "null" && it.isNotBlank() }
                ?: ""
        }
    }
    if (tracking.isBlank()) {
        Log.d(TAG, "turbovio: no tracking header (${response.code})")
        return false
    }
    val plain = turbovioDecrypt(tracking, host)
    val stream = runCatching { JSONObject(plain ?: "") }.getOrNull()?.optJSONObject("stream")
    if (stream == null) {
        Log.d(TAG, "turbovio: no stream in tracking payload")
        return false
    }
    val chosen = listOf("hls", "tiktok", "tiktok_alt", "direct").firstNotNullOfOrNull { key ->
        val url = stream.optString(key).trim()
        if (url.startsWith("http")) key to url else null
    }
    if (chosen == null) {
        Log.d(TAG, "turbovio: no source in stream")
        return false
    }
    val (key, url) = chosen
    callback(
        newExtractorLink(
            "Kurakura21",
            "Kurakura21 $serverLabel",
            url,
            type = ExtractorLinkType.M3U8
        ) {
            this.referer = src
            this.headers = mapOf(
                "User-Agent" to KURAKURA_UA,
                "Referer" to src,
                "Origin" to origin
            )
            this.quality = Qualities.Unknown.value
        }
    )
    Log.d(TAG, "turbovio: $key link on ${kurakuraHostOf(url)}")
    return true
}

private class KurakuraSeen(
    val url: String,
    val userAgent: String?,
    val origin: String?,
    val referer: String?
)

private val BYSE_MANIFEST = Regex("""\.(m3u8|mpd)(\?|$)""", RegexOption.IGNORE_CASE)

private const val BYSE_CLICK_JS = """
    (function () {
        var gate = document.querySelector('.captcha-gate__play');
        if (gate) { gate.click(); return 'gate'; }
        var play = document.querySelector('.jw-display-icon-container, .jw-icon-playback, .jw-icon-display');
        if (play) { play.click(); return 'play'; }
        return '';
    })();
"""

/**
 * Byse (kr21.click). /e/<code>/<title> hands the player to the custom embed domain in
 * embed_frame_url (e.g. bxpway.org/<prefix>/<code>). The page on that domain waits for a
 * "moonwalk-embed-context" postMessage from its parent with the video details; loaded top-level
 * by us, a message to itself is accepted because window.parent === window. Once the handshake is
 * in, the player calls its own settings, shows a captcha gate whose PoW / fingerprint checks are
 * solved by its own script, and requests the HLS master. We click the gate and take the manifest
 * request from the WebView, keeping the headers it sent.
 */
internal suspend fun kurakuraResolveByse(
    src: String,
    serverLabel: String,
    mainUrl: String,
    appContext: Context,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val uri = runCatching { URI(src) }.getOrNull() ?: return false
    val embedOrigin = originOf(src)
    val segments = uri.path.orEmpty().trim('/').split('/').filter { it.isNotBlank() }
    val code = if (segments.firstOrNull()?.equals("e", true) == true) {
        segments.getOrNull(1)
    } else {
        segments.lastOrNull()
    } ?: return false

    val mainHost = runCatching { URI(mainUrl).host }.getOrNull()
        ?.removePrefix("www.")?.lowercase()?.takeIf { it.isNotBlank() } ?: "kurakura21.net"
    val mainReferer = "$mainUrl/"
    val details = runCatching {
        app.get(
            "$embedOrigin/api/videos/$code/embed/details",
            headers = mapOf(
                "User-Agent" to KURAKURA_UA,
                "Accept" to "application/json, text/plain, */*",
                "Referer" to src,
                "Origin" to embedOrigin,
                "X-Embed-Origin" to mainHost,
                "X-Embed-Referer" to mainReferer,
                "X-Embed-Parent" to src
            )
        ).text
    }.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    val frameUrl = details?.optString("embed_frame_url")?.trim()?.takeIf { it.startsWith("http") }
    val targetUrl = frameUrl ?: src
    val targetIsFrame = frameUrl != null
    val targetCode = runCatching {
        URI(targetUrl).path.orEmpty().trim('/').split('/').filter { it.isNotBlank() }.lastOrNull()
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: code

    val handshakeJs = if (targetIsFrame) {
        val info = details
        val detailsJson = JSONObject().apply {
            put("id", info.optLong("id"))
            put("code", targetCode)
            put("title", info.optString("title", ""))
            put("posterUrl", info.optString("poster_url", ""))
            put("description", info.optString("description", ""))
            put("createdAt", info.optString("created_at", ""))
            put("ownerPrivate", info.optBoolean("owner_private", false))
        }
        val message = JSONObject().apply {
            put("type", "moonwalk-embed-context")
            put("host", mainHost)
            put("referrer", mainReferer)
            put("parentFrame", src)
            put("details", detailsJson)
        }
        "window.postMessage($message, '*'); 'sent';"
    } else null

    val manifests = ConcurrentLinkedQueue<KurakuraSeen>()
    val settingsRequested = AtomicBoolean(false)
    var webView: WebView? = null
    var webViewUa: String? = null

    withContext(Dispatchers.Main) {
        webView = WebView(appContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            webViewUa = settings.userAgentString
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url.toString()
                    if (url.contains("/embed/settings")) settingsRequested.set(true)
                    if (BYSE_MANIFEST.containsMatchIn(url)) {
                        fun header(name: String) = request.requestHeaders?.entries
                            ?.firstOrNull { it.key.equals(name, true) }?.value
                        manifests.add(
                            KurakuraSeen(
                                url,
                                header("User-Agent"),
                                header("Origin"),
                                header("Referer")
                            )
                        )
                    }
                    return null
                }
            }
            Log.d(TAG, "byse webview: ${kurakuraHostOf(targetUrl)} (frame=$targetIsFrame)")
            if (targetIsFrame) loadUrl(targetUrl) else loadUrl(targetUrl, mapOf("Referer" to mainReferer))
        }
    }

    suspend fun evalString(js: String): String? {
        val result = CompletableDeferred<String?>()
        withContext(Dispatchers.Main) {
            val wv = webView
            if (wv == null) {
                result.complete(null)
            } else {
                wv.evaluateJavascript(js) { raw ->
                    val parsed = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                    val fallback = if (raw == null || raw == "null") null else raw.trim('"')
                    result.complete(parsed ?: fallback)
                }
            }
        }
        return result.await()
    }

    val started = System.currentTimeMillis()
    val timeoutMs = 60_000L
    var lastHandshake = 0L
    var handshakeDone = false
    var firstSeen: KurakuraSeen? = null
    try {
        while (System.currentTimeMillis() - started < timeoutMs) {
            delay(350)
            val queued = manifests.peek()
            if (queued != null) {
                firstSeen = queued
                break
            }
            if (handshakeJs != null && !handshakeDone) {
                val settingsSeen = settingsRequested.get()
                val gateSeen = settingsSeen || evalString("document.querySelector('.captcha-gate__play') ? '1' : ''") == "1"
                if (gateSeen) {
                    handshakeDone = true
                    Log.d(TAG, "byse handshake accepted")
                } else {
                    val now = System.currentTimeMillis()
                    if (now - lastHandshake > 1200) {
                        val ready = evalString("document.readyState")
                        if (ready == "complete" || ready == "interactive") {
                            evalString(handshakeJs)
                            lastHandshake = now
                            Log.d(TAG, "byse handshake sent ($ready)")
                        }
                    }
                }
            }
            if (handshakeJs == null || handshakeDone) {
                val clicked = evalString(BYSE_CLICK_JS)
                if (!clicked.isNullOrBlank()) delay(1100)
            }
        }
    } catch (e: Exception) {
        Log.d(TAG, "byse webview loop failed: $e")
    } finally {
        withContext(Dispatchers.Main) {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }

    val seen = firstSeen ?: manifests.peek()
    if (seen == null) {
        Log.d(TAG, "byse: no manifest within timeout (settings=${settingsRequested.get()})")
        return false
    }

    val targetOrigin = originOf(targetUrl)
    val linkReferer = seen.referer?.takeIf { it.isNotBlank() } ?: "$targetOrigin/"
    val linkOrigin = seen.origin?.takeIf { it.isNotBlank() } ?: targetOrigin
    val linkHeaders = mutableMapOf<String, String>()
    linkHeaders["User-Agent"] = seen.userAgent?.takeIf { it.isNotBlank() } ?: webViewUa ?: KURAKURA_UA
    linkHeaders["Referer"] = linkReferer
    linkHeaders["Origin"] = linkOrigin
    runCatching { CookieManager.getInstance().getCookie(seen.url) }.getOrNull()
        ?.takeIf { it.isNotBlank() }?.let { linkHeaders["Cookie"] = it }

    callback(
        newExtractorLink(
            "Kurakura21",
            "Kurakura21 $serverLabel",
            seen.url,
            type = if (seen.url.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
        ) {
            this.referer = linkReferer
            this.headers = linkHeaders
            this.quality = Qualities.Unknown.value
        }
    )
    Log.d(TAG, "byse: link on ${kurakuraHostOf(seen.url)}")
    return true
}
